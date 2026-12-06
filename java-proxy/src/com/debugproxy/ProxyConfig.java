package com.debugproxy;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Loads and validates configuration from a UTF-8 .properties file.
 * Supports both simple flat single-route properties and multi-domain / multi-prefix routes.
 */
public final class ProxyConfig {

    public static final class ConfigException extends Exception {
        private static final long serialVersionUID = 1L;

        public ConfigException(String message) {
            super(message);
        }

        public ConfigException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class ParsedBaseUrl {
        private final String rawUrl;
        private final String host;
        private final int port;
        private final String basePath;
        private final String netloc;
        private final String defaultHostHeader;
        private final String origin;

        public ParsedBaseUrl(String rawUrl) throws ConfigException {
            if (rawUrl == null || rawUrl.trim().isEmpty()) {
                throw new ConfigException("Base URL must not be empty");
            }
            this.rawUrl = rawUrl.trim();
            URI uri;
            try {
                uri = new URI(this.rawUrl);
            } catch (URISyntaxException e) {
                throw new ConfigException("Invalid base URL: " + this.rawUrl, e);
            }
            String scheme = uri.getScheme();
            if (scheme == null || !"http".equalsIgnoreCase(scheme)) {
                throw new ConfigException("Only 'http://' base URLs are supported, got: " + this.rawUrl);
            }
            if (uri.getRawUserInfo() != null) {
                throw new ConfigException("Base URL must not contain credentials: " + this.rawUrl);
            }
            if ((uri.getRawQuery() != null && !uri.getRawQuery().isEmpty())
                    || (uri.getRawFragment() != null && !uri.getRawFragment().isEmpty())) {
                throw new ConfigException("Base URL must not contain query or fragment: " + this.rawUrl);
            }
            String rawHost = uri.getHost();
            if (rawHost == null || rawHost.trim().isEmpty()) {
                throw new ConfigException("Base URL is missing host: " + this.rawUrl);
            }
            // Strip IPv6 brackets if URI.getHost() retained them
            String cleanHost = rawHost.trim();
            if (cleanHost.startsWith("[") && cleanHost.endsWith("]")) {
                cleanHost = cleanHost.substring(1, cleanHost.length() - 1);
            }
            int resolvedPort = uri.getPort();
            if (resolvedPort == -1) {
                resolvedPort = 80;
            }
            if (resolvedPort < 1 || resolvedPort > 65535) {
                throw new ConfigException("Port out of range in base URL: " + this.rawUrl);
            }

            this.host = cleanHost;
            this.port = resolvedPort;
            String rawPath = uri.getRawPath();
            if (rawPath == null) {
                rawPath = "";
            }
            while (rawPath.endsWith("/")) {
                rawPath = rawPath.substring(0, rawPath.length() - 1);
            }
            this.basePath = rawPath;

            String formattedHost = cleanHost.indexOf(':') >= 0 ? "[" + cleanHost + "]" : cleanHost;
            this.netloc = formattedHost + ":" + this.port;
            this.defaultHostHeader = (this.port == 80) ? formattedHost : this.netloc;
            this.origin = "http://" + this.defaultHostHeader;
        }

        public String getRawUrl() {
            return rawUrl;
        }

        public String getHost() {
            return host;
        }

        public int getPort() {
            return port;
        }

        public String getBasePath() {
            return basePath;
        }

        public String getNetloc() {
            return netloc;
        }

        public String getDefaultHostHeader() {
            return defaultHostHeader;
        }

        public String getOrigin() {
            return origin;
        }
    }

    public static final class LocalRule {
        private final String rawPrefix;
        private final String matchPrefix;
        private final ParsedBaseUrl localBase;
        private final boolean stripPrefix;
        private final String localHostHeaderMode;

        public LocalRule(String prefix, String localBaseUrl, boolean stripPrefix, String localHostHeaderMode)
                throws ConfigException {
            if (prefix == null || prefix.trim().isEmpty()) {
                throw new ConfigException("Local rule prefix must not be empty");
            }
            String clean = prefix.trim();
            if (!clean.startsWith("/")) {
                clean = "/" + clean;
            }
            this.rawPrefix = clean;
            String normalized = clean;
            while (normalized.length() > 1 && normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            this.matchPrefix = normalized.isEmpty() ? "/" : normalized;
            this.localBase = new ParsedBaseUrl(localBaseUrl);
            this.stripPrefix = stripPrefix;
            if (localHostHeaderMode == null || localHostHeaderMode.trim().isEmpty()) {
                throw new ConfigException("local.host.mode must not be empty");
            }
            this.localHostHeaderMode = localHostHeaderMode.trim();
        }

        public String getRawPrefix() {
            return rawPrefix;
        }

        public String getMatchPrefix() {
            return matchPrefix;
        }

        public ParsedBaseUrl getLocalBase() {
            return localBase;
        }

        public boolean isStripPrefix() {
            return stripPrefix;
        }

        public String getLocalHostHeaderMode() {
            return localHostHeaderMode;
        }
    }

    public static final class RouteConfig {
        private final String host;
        private final ParsedBaseUrl upstreamBase;
        private final String upstreamHostHeader;
        private final List<LocalRule> localRules;

        public RouteConfig(String host, String upstreamBaseUrl, String upstreamHostHeader, List<LocalRule> rules)
                throws ConfigException {
            if (host == null || host.trim().isEmpty()) {
                throw new ConfigException("Route host must not be empty");
            }
            this.host = host.trim().toLowerCase(Locale.ROOT);
            this.upstreamBase = new ParsedBaseUrl(upstreamBaseUrl);
            String uh = (upstreamHostHeader != null) ? upstreamHostHeader.trim() : "";
            this.upstreamHostHeader = uh.isEmpty() ? host.trim() : uh;

            Set<String> seenPrefixes = new HashSet<String>();
            List<LocalRule> sorted = new ArrayList<LocalRule>();
            for (LocalRule r : rules) {
                if (!seenPrefixes.add(r.getMatchPrefix())) {
                    throw new ConfigException(
                            "Duplicate normalized prefix '" + r.getMatchPrefix() + "' in route '" + this.host + "'");
                }
                sorted.add(r);
            }
            Collections.sort(sorted, new Comparator<LocalRule>() {
                @Override
                public int compare(LocalRule a, LocalRule b) {
                    return Integer.compare(b.getMatchPrefix().length(), a.getMatchPrefix().length());
                }
            });
            this.localRules = Collections.unmodifiableList(sorted);
        }

        public String getHost() {
            return host;
        }

        public ParsedBaseUrl getUpstreamBase() {
            return upstreamBase;
        }

        public String getUpstreamHostHeader() {
            return upstreamHostHeader;
        }

        public List<LocalRule> getLocalRules() {
            return localRules;
        }
    }

    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern IPV6_CHAR_PATTERN = Pattern.compile("^[0-9a-fA-F:.]+$");

    private final String listenHost;
    private final int listenPort;
    private final List<RouteConfig> routes;
    private final int requestTimeoutSeconds;
    private final int connectTimeoutSeconds;
    private final long maxBodyBytes;
    private final long maxResponseBodyBytes;
    private final int workerThreads;
    private final int maxPendingRequests;
    private final boolean strictHostCheck;
    private final boolean rewriteLocation;
    private final boolean rewriteLocalCookieDomain;
    private final boolean addForwardedHeaders;
    private final boolean allowUpstreamHostname;
    private final int maxProxyHops;
    private final String upstreamClientMode;
    private final String logFile;

    private ProxyConfig(
            String listenHost,
            int listenPort,
            List<RouteConfig> routes,
            int requestTimeoutSeconds,
            int connectTimeoutSeconds,
            long maxBodyBytes,
            long maxResponseBodyBytes,
            int workerThreads,
            int maxPendingRequests,
            boolean strictHostCheck,
            boolean rewriteLocation,
            boolean rewriteLocalCookieDomain,
            boolean addForwardedHeaders,
            boolean allowUpstreamHostname,
            int maxProxyHops,
            String upstreamClientMode,
            String logFile) {
        this.listenHost = listenHost;
        this.listenPort = listenPort;
        this.routes = Collections.unmodifiableList(routes);
        this.requestTimeoutSeconds = requestTimeoutSeconds;
        this.connectTimeoutSeconds = connectTimeoutSeconds;
        this.maxBodyBytes = maxBodyBytes;
        this.maxResponseBodyBytes = maxResponseBodyBytes;
        this.workerThreads = workerThreads;
        this.maxPendingRequests = maxPendingRequests;
        this.strictHostCheck = strictHostCheck;
        this.rewriteLocation = rewriteLocation;
        this.rewriteLocalCookieDomain = rewriteLocalCookieDomain;
        this.addForwardedHeaders = addForwardedHeaders;
        this.allowUpstreamHostname = allowUpstreamHostname;
        this.maxProxyHops = maxProxyHops;
        this.upstreamClientMode = upstreamClientMode;
        this.logFile = logFile;
    }

    public String getListenHost() {
        return listenHost;
    }

    public int getListenPort() {
        return listenPort;
    }

    public List<RouteConfig> getRoutes() {
        return routes;
    }

    public int getRequestTimeoutSeconds() {
        return requestTimeoutSeconds;
    }

    public int getConnectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    public long getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public long getMaxResponseBodyBytes() {
        return maxResponseBodyBytes;
    }

    public int getWorkerThreads() {
        return workerThreads;
    }

    public int getMaxPendingRequests() {
        return maxPendingRequests;
    }

    public boolean isStrictHostCheck() {
        return strictHostCheck;
    }

    public boolean isRewriteLocation() {
        return rewriteLocation;
    }

    public boolean isRewriteLocalCookieDomain() {
        return rewriteLocalCookieDomain;
    }

    public boolean isAddForwardedHeaders() {
        return addForwardedHeaders;
    }

    public boolean isAllowUpstreamHostname() {
        return allowUpstreamHostname;
    }

    public int getMaxProxyHops() {
        return maxProxyHops;
    }

    public String getUpstreamClientMode() {
        return upstreamClientMode;
    }

    public String getLogFile() {
        return logFile;
    }

    public static ProxyConfig loadFromFile(String path) throws ConfigException {
        File file = new File(path);
        if (!file.isFile()) {
            throw new ConfigException("Config file does not exist: " + path);
        }
        Properties props = new Properties();
        InputStreamReader reader = null;
        try {
            reader = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8);
            props.load(reader);
        } catch (IOException e) {
            throw new ConfigException("Failed to read config file: " + path, e);
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException ignored) {
                }
            }
        }

        String listenHost = getTrimmed(props, "listen.host", "127.0.0.1");
        if (listenHost.isEmpty()) {
            throw new ConfigException("listen.host must not be empty");
        }
        int listenPort = getInt(props, "listen.port", 80);
        if (listenPort < 1 || listenPort > 65535) {
            throw new ConfigException("listen.port must be between 1 and 65535");
        }

        int requestTimeoutSeconds = getInt(props, "timeout.seconds", 30);
        int connectTimeoutSeconds = getInt(props, "connect.timeout.seconds", 10);
        if (requestTimeoutSeconds <= 0 || connectTimeoutSeconds <= 0) {
            throw new ConfigException("Timeouts must be > 0");
        }

        long maxBodyBytes = getLong(props, "max.body.bytes", 10485760L);
        long maxResponseBodyBytes = getLong(props, "max.response.body.bytes", 0L);
        if (maxBodyBytes < 0 || maxResponseBodyBytes < 0) {
            throw new ConfigException("max.body.bytes and max.response.body.bytes must be >= 0");
        }

        int workerThreads = getInt(props, "worker.threads", 32);
        int maxPendingRequests = getInt(props, "max.pending.requests", 128);
        if (workerThreads < 1 || maxPendingRequests < 0) {
            throw new ConfigException("worker.threads must be >= 1 and max.pending.requests >= 0");
        }

        int maxProxyHops = getInt(props, "max.proxy.hops", 2);
        if (maxProxyHops < 1) {
            throw new ConfigException("max.proxy.hops must be >= 1");
        }

        boolean rewriteLocation = getBool(props, "rewrite.location", true);
        boolean rewriteLocalCookieDomain = getBool(props, "rewrite.local.cookie.domain", true);
        boolean addForwardedHeaders = getBool(props, "add.forwarded.headers", true);
        boolean allowUpstreamHostname = getBool(props, "allow.upstream.hostname", false);
        String upstreamClientMode = getTrimmed(props, "upstream.client", "auto").toLowerCase(Locale.ROOT);
        if (!"auto".equals(upstreamClientMode)
                && !"socket".equals(upstreamClientMode)
                && !"urlconnection".equals(upstreamClientMode)) {
            throw new ConfigException("upstream.client must be one of auto|socket|urlconnection");
        }
        String logFile = getTrimmed(props, "log.file", "");

        String routesRaw = getTrimmed(props, "routes", "");
        boolean hasMultiRoutes = !routesRaw.isEmpty();
        List<RouteConfig> routes = new ArrayList<RouteConfig>();

        if (hasMultiRoutes) {
            Set<String> seenHosts = new HashSet<String>();
            String[] routeIds = routesRaw.split(",");
            for (String rawId : routeIds) {
                String id = rawId.trim();
                if (id.isEmpty()) {
                    continue;
                }
                String host = getTrimmed(props, "route." + id + ".host", "");
                String upstreamBase = getTrimmed(props, "route." + id + ".upstream.base", "");
                String upstreamHost = getTrimmed(props, "route." + id + ".upstream.host", host);
                String rulesRaw = getTrimmed(props, "route." + id + ".rules", "");
                List<LocalRule> rules = new ArrayList<LocalRule>();
                if (!rulesRaw.isEmpty()) {
                    for (String rawRuleId : rulesRaw.split(",")) {
                        String rid = rawRuleId.trim();
                        if (rid.isEmpty()) {
                            continue;
                        }
                        String rPrefix = getTrimmed(props, "route." + id + ".rule." + rid + ".prefix", "");
                        String rLocalBase = getTrimmed(props, "route." + id + ".rule." + rid + ".local.base", "");
                        boolean rStrip = getBool(props, "route." + id + ".rule." + rid + ".strip.prefix", true);
                        String rHostMode = getTrimmed(props, "route." + id + ".rule." + rid + ".host.mode", "target");
                        rules.add(new LocalRule(rPrefix, rLocalBase, rStrip, rHostMode));
                    }
                }
                RouteConfig rc = new RouteConfig(host, upstreamBase, upstreamHost, rules);
                if (!seenHosts.add(rc.getHost())) {
                    throw new ConfigException("Duplicate route host: " + rc.getHost());
                }
                routes.add(rc);
            }
            if (routes.isEmpty()) {
                throw new ConfigException("'routes' is set but no valid route definitions were found");
            }
        } else {
            String prefix = getTrimmed(props, "prefix", "/_web_argm/");
            String localBase = getTrimmed(props, "local.base", "");
            String upstreamBase = getTrimmed(props, "upstream.base", "");
            String upstreamHost = getTrimmed(props, "upstream.host", "");
            if (upstreamHost.isEmpty()) {
                throw new ConfigException("upstream.host is required in single-route config");
            }
            boolean stripPrefix = getBool(props, "local.strip.prefix", true);
            String localHostMode = getTrimmed(props, "local.host.mode", "target");
            LocalRule rule = new LocalRule(prefix, localBase, stripPrefix, localHostMode);
            routes.add(new RouteConfig(upstreamHost, upstreamBase, upstreamHost, Collections.singletonList(rule)));
        }

        boolean strictHostCheck = getBool(props, "strict.host.check", hasMultiRoutes);

        ProxyConfig config = new ProxyConfig(
                listenHost,
                listenPort,
                routes,
                requestTimeoutSeconds,
                connectTimeoutSeconds,
                maxBodyBytes,
                maxResponseBodyBytes,
                workerThreads,
                maxPendingRequests,
                strictHostCheck,
                rewriteLocation,
                rewriteLocalCookieDomain,
                addForwardedHeaders,
                allowUpstreamHostname,
                maxProxyHops,
                upstreamClientMode,
                logFile);
        validateConfig(config);
        return config;
    }

    public static void validateConfig(ProxyConfig config) throws ConfigException {
        for (RouteConfig route : config.getRoutes()) {
            if (!config.isAllowUpstreamHostname() && !isIpLiteral(route.getUpstreamBase().getHost())) {
                throw new ConfigException(
                        "upstream.base '" + route.getUpstreamBase().getRawUrl()
                                + "' uses a hostname instead of an IP literal. "
                                + "To prevent /etc/hosts DNS proxy loops, configure the real upstream IP literal "
                                + "(or set allow.upstream.hostname=true explicitly if you use an unmapped internal domain).");
            }
            checkNotSelfTarget(
                    config.getListenHost(),
                    config.getListenPort(),
                    route.getUpstreamBase(),
                    "upstream.base (route " + route.getHost() + ")");
            for (LocalRule rule : route.getLocalRules()) {
                checkNotSelfTarget(
                        config.getListenHost(),
                        config.getListenPort(),
                        rule.getLocalBase(),
                        "local.base (prefix " + rule.getRawPrefix() + ")");
            }
        }
    }

    public static boolean isIpLiteral(String host) {
        if (host == null) {
            return false;
        }
        String h = host.trim();
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if (h.isEmpty()) {
            return false;
        }
        if (IPV4_PATTERN.matcher(h).matches()) {
            return true;
        }
        if (h.indexOf(':') >= 0 && IPV6_CHAR_PATTERN.matcher(h).matches()) {
            try {
                // Safe: literal IPv6 syntax does not trigger DNS resolution in InetAddress.getByName
                InetAddress.getByName("[" + h + "]");
                return true;
            } catch (UnknownHostException e) {
                return false;
            }
        }
        return false;
    }

    public static String normalizeIpOrHost(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if (isIpLiteral(h)) {
            try {
                String input = (h.indexOf(':') >= 0) ? "[" + h + "]" : h;
                return InetAddress.getByName(input).getHostAddress().toLowerCase(Locale.ROOT);
            } catch (UnknownHostException ignored) {
                return h;
            }
        }
        return h;
    }

    public static boolean isLoopbackHost(String host) {
        String h = normalizeIpOrHost(host);
        if ("localhost".equals(h)) {
            return true;
        }
        if (isIpLiteral(h)) {
            try {
                String input = (h.indexOf(':') >= 0) ? "[" + h + "]" : h;
                return InetAddress.getByName(input).isLoopbackAddress();
            } catch (UnknownHostException ignored) {
                return false;
            }
        }
        return false;
    }

    public static boolean isWildcardHost(String host) {
        String h = normalizeIpOrHost(host);
        return "0.0.0.0".equals(h) || "::".equals(h) || "0:0:0:0:0:0:0:0".equals(h);
    }

    private static void checkNotSelfTarget(String listenHost, int listenPort, ParsedBaseUrl target, String label)
            throws ConfigException {
        if (target.getPort() != listenPort) {
            return;
        }
        String lh = normalizeIpOrHost(listenHost);
        String th = normalizeIpOrHost(target.getHost());
        if (lh.equals(th)) {
            throw new ConfigException(
                    "Self-loop detected: " + label + " (" + target.getRawUrl()
                            + ") points to the proxy's own listen address " + listenHost + ":" + listenPort);
        }
        if ((isLoopbackHost(lh) || isWildcardHost(lh)) && (isLoopbackHost(th) || isWildcardHost(th))) {
            throw new ConfigException(
                    "Self-loop detected: " + label + " (" + target.getRawUrl()
                            + ") targets loopback on the same port as proxy " + listenHost + ":" + listenPort);
        }
    }

    private static String getTrimmed(Properties props, String key, String def) {
        String val = props.getProperty(key);
        return (val == null) ? def : val.trim();
    }

    private static int getInt(Properties props, String key, int def) throws ConfigException {
        String val = props.getProperty(key);
        if (val == null || val.trim().isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            throw new ConfigException("Invalid integer for '" + key + "': " + val, e);
        }
    }

    private static long getLong(Properties props, String key, long def) throws ConfigException {
        String val = props.getProperty(key);
        if (val == null || val.trim().isEmpty()) {
            return def;
        }
        try {
            return Long.parseLong(val.trim());
        } catch (NumberFormatException e) {
            throw new ConfigException("Invalid long integer for '" + key + "': " + val, e);
        }
    }

    private static boolean getBool(Properties props, String key, boolean def) throws ConfigException {
        String val = props.getProperty(key);
        if (val == null || val.trim().isEmpty()) {
            return def;
        }
        String low = val.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(low) || "1".equals(low) || "yes".equals(low)) {
            return true;
        }
        if ("false".equals(low) || "0".equals(low) || "no".equals(low)) {
            return false;
        }
        throw new ConfigException("Invalid boolean for '" + key + "': " + val);
    }
}
