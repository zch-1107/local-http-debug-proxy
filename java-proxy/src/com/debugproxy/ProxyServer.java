package com.debugproxy;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JDK 8 HttpServer-based transparent reverse proxy server with bounded thread pool.
 */
public final class ProxyServer {

    private static final int STREAM_CHUNK_SIZE = 65536;

    private final ProxyConfig config;
    private final ProxyLogger logger;
    private final String instanceId;
    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final UpstreamClient urlConnClient;
    private final UpstreamClient socketClient;

    public ProxyServer(ProxyConfig config, final ProxyLogger logger) throws IOException {
        this.config = config;
        this.logger = logger;
        this.instanceId = config.getListenHost() + ":" + config.getListenPort() + ":"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        this.urlConnClient = new HttpUrlConnectionUpstreamClient();
        this.socketClient = new SocketUpstreamClient();

        InetSocketAddress bindAddr = new InetSocketAddress(config.getListenHost(), config.getListenPort());
        this.server = HttpServer.create(bindAddr, 128);

        int workers = config.getWorkerThreads();
        int maxPending = config.getMaxPendingRequests();
        BlockingQueue<Runnable> queue = (maxPending > 0)
                ? new ArrayBlockingQueue<Runnable>(maxPending)
                : new SynchronousQueue<Runnable>();

        ThreadFactory threadFactory = new ThreadFactory() {
            private final AtomicInteger counter = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "proxy-worker-" + counter.getAndIncrement());
                t.setDaemon(false);
                return t;
            }
        };

        RejectedExecutionHandler rejectedHandler = new RejectedExecutionHandler() {
            @Override
            public void rejectedExecution(Runnable r, ThreadPoolExecutor exec) {
                logger.warn("Rejected incoming request because worker pool and pending queue are saturated");
                throw new RejectedExecutionException("Proxy worker queue is full");
            }
        };

        this.executor = new ThreadPoolExecutor(
                workers,
                workers,
                60L,
                TimeUnit.SECONDS,
                queue,
                threadFactory,
                rejectedHandler);

        this.server.setExecutor(this.executor);
        this.server.createContext("/", new ProxyHandler());
    }

    public void start() {
        server.start();
    }

    public void stopGracefully(int delaySeconds) {
        logger.info("Stopping Java HTTP debug proxy...");
        try {
            server.stop(delaySeconds);
        } catch (Exception e) {
            logger.warn("Error while stopping HttpServer: " + e.getMessage());
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(Math.max(delaySeconds, 2), TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        logger.info("Java HTTP debug proxy stopped.");
    }

    private UpstreamClient selectClient(String method, HeaderFilter.FramingInfo framing) {
        String mode = config.getUpstreamClientMode();
        if ("socket".equals(mode)) {
            return socketClient;
        }
        if ("urlconnection".equals(mode)) {
            return urlConnClient;
        }
        // auto mode: HttpURLConnection does not support PATCH or body-bearing GET/HEAD/DELETE/OPTIONS cleanly
        if ("PATCH".equals(method)) {
            return socketClient;
        }
        boolean hasBody = (framing.getMode() == HeaderFilter.BodyMode.CHUNKED)
                || (framing.getMode() == HeaderFilter.BodyMode.FIXED && framing.getContentLength() > 0);
        if (hasBody && ("GET".equals(method) || "HEAD".equals(method)
                || "DELETE".equals(method) || "OPTIONS".equals(method))) {
            return socketClient;
        }
        return urlConnClient;
    }

    private final class ProxyHandler implements HttpHandler {

        @Override
        public void handle(HttpExchange exchange) {
            long startNs = System.nanoTime();
            String method = exchange.getRequestMethod() != null
                    ? exchange.getRequestMethod().toUpperCase(Locale.ROOT)
                    : "GET";
            boolean headOnly = "HEAD".equals(method);
            String rawRequestPath = (exchange.getRequestURI() != null)
                    ? exchange.getRequestURI().toString()
                    : "/";

            String routeKind = "PROXY";
            String targetDisplay = null;
            boolean responseStarted = false;
            Integer committedStatus = null;

            try {
                if ("CONNECT".equals(method)) {
                    throw new HeaderFilter.ProxyHttpException(
                            405,
                            "Method Not Allowed",
                            "CONNECT tunneling is not supported by this HTTP debug proxy");
                }
                if (!HeaderFilter.SUPPORTED_METHODS.contains(method)) {
                    throw new HeaderFilter.ProxyHttpException(
                            405, "Method Not Allowed", "Unsupported HTTP method: " + method);
                }

                List<HeaderFilter.HeaderEntry> reqHeaders = flattenHeaders(exchange.getRequestHeaders());
                HeaderFilter.checkWebSocketUpgrade(reqHeaders);

                String incomingHost = null;
                for (HeaderFilter.HeaderEntry entry : reqHeaders) {
                    if ("host".equalsIgnoreCase(entry.getName()) && entry.getValue() != null) {
                        incomingHost = entry.getValue().trim();
                        break;
                    }
                }

                RouteMatcher.MatchResult match = RouteMatcher.resolve(
                        config, exchange.getRequestURI(), incomingHost);
                routeKind = match.getRouteKind();
                targetDisplay = match.getTargetBase().getOrigin() + match.getFinalTargetPath();

                HeaderFilter.FramingInfo framing = HeaderFilter.validateRequestFraming(reqHeaders);
                if (framing.getMode() == HeaderFilter.BodyMode.FIXED
                        && config.getMaxBodyBytes() > 0
                        && framing.getContentLength() > config.getMaxBodyBytes()) {
                    throw new HeaderFilter.PayloadTooLargeException(config.getMaxBodyBytes());
                }

                String nextLoopHeader = HeaderFilter.checkAndBuildLoopHeader(
                        reqHeaders, instanceId, config.getMaxProxyHops());

                Set<String> connTokens = HeaderFilter.extractConnectionTokens(reqHeaders);
                Set<String> stripSet = new HashSet<String>(HeaderFilter.HOP_BY_HOP_HEADERS);
                stripSet.addAll(HeaderFilter.REQUEST_ONLY_STRIP_HEADERS);
                stripSet.addAll(connTokens);
                stripSet.add(HeaderFilter.LOOP_HEADER.toLowerCase(Locale.ROOT));

                InetSocketAddress remote = exchange.getRemoteAddress();
                String clientIp = (remote != null && remote.getAddress() != null)
                        ? remote.getAddress().getHostAddress()
                        : "127.0.0.1";

                List<HeaderFilter.HeaderEntry> forwardedHeaders = new ArrayList<HeaderFilter.HeaderEntry>();
                boolean hasXff = false;
                boolean hasXfh = false;
                boolean hasXfp = false;

                for (HeaderFilter.HeaderEntry entry : reqHeaders) {
                    String low = entry.getName().toLowerCase(Locale.ROOT);
                    if (stripSet.contains(low)) {
                        continue;
                    }
                    if ("x-forwarded-for".equals(low)) {
                        hasXff = true;
                        if (config.isAddForwardedHeaders()) {
                            forwardedHeaders.add(new HeaderFilter.HeaderEntry(
                                    entry.getName(), entry.getValue() + ", " + clientIp));
                        } else {
                            forwardedHeaders.add(entry);
                        }
                        continue;
                    }
                    if ("x-forwarded-host".equals(low)) {
                        hasXfh = true;
                    } else if ("x-forwarded-proto".equals(low)) {
                        hasXfp = true;
                    }
                    forwardedHeaders.add(entry);
                }

                if (config.isAddForwardedHeaders()) {
                    if (!hasXff) {
                        forwardedHeaders.add(new HeaderFilter.HeaderEntry("X-Forwarded-For", clientIp));
                    }
                    if (!hasXfh && match.getPublicHost() != null && !match.getPublicHost().isEmpty()) {
                        forwardedHeaders.add(new HeaderFilter.HeaderEntry("X-Forwarded-Host", match.getPublicHost()));
                    }
                    if (!hasXfp) {
                        forwardedHeaders.add(new HeaderFilter.HeaderEntry("X-Forwarded-Proto", "http"));
                    }
                }

                UpstreamClient client = selectClient(method, framing);
                UpstreamClient.UpstreamRequest upReq = new UpstreamClient.UpstreamRequest(
                        method,
                        match.getTargetBase(),
                        match.getFinalTargetPath(),
                        match.getOutgoingHost(),
                        nextLoopHeader,
                        forwardedHeaders,
                        framing,
                        exchange.getRequestBody(),
                        config.getConnectTimeoutSeconds() * 1000,
                        config.getRequestTimeoutSeconds() * 1000,
                        config.getMaxBodyBytes());

                UpstreamClient.UpstreamResponse upResp = client.execute(upReq);
                try {
                    int statusCode = upResp.getStatusCode();
                    List<HeaderFilter.HeaderEntry> respHeaders = upResp.getHeaders();
                    Set<String> respConnTokens = HeaderFilter.extractConnectionTokens(respHeaders);
                    Set<String> respStrip = new HashSet<String>(HeaderFilter.HOP_BY_HOP_HEADERS);
                    respStrip.addAll(HeaderFilter.RESPONSE_ONLY_STRIP_HEADERS);
                    respStrip.addAll(respConnTokens);

                    boolean isBodyless = headOnly
                            || (statusCode >= 100 && statusCode < 200)
                            || HeaderFilter.BODYLESS_STATUS_CODES.contains(Integer.valueOf(statusCode));

                    long upstreamCl = upResp.getContentLength();
                    if (!isBodyless
                            && config.getMaxResponseBodyBytes() > 0
                            && upstreamCl > config.getMaxResponseBodyBytes()) {
                        throw new HeaderFilter.ResponseTooLargeException(config.getMaxResponseBodyBytes());
                    }

                    Headers clientRespHeaders = exchange.getResponseHeaders();
                    boolean isRedirect = HeaderFilter.REDIRECT_STATUS_CODES.contains(Integer.valueOf(statusCode));
                    boolean isLocal = (match.getLocalRule() != null);

                    for (HeaderFilter.HeaderEntry h : respHeaders) {
                        String low = h.getName().toLowerCase(Locale.ROOT);
                        if (respStrip.contains(low)) {
                            continue;
                        }
                        String val = h.getValue();
                        if ("location".equals(low) && config.isRewriteLocation() && isRedirect) {
                            val = HeaderFilter.rewriteLocationValue(
                                    val, match.getPublicHost(), match.getRoute(), match.getLocalRule());
                        } else if ("set-cookie".equals(low)
                                && isLocal
                                && config.isRewriteLocalCookieDomain()) {
                            val = HeaderFilter.rewriteLocalSetCookieValue(val);
                        }
                        clientRespHeaders.add(h.getName(), val);
                    }

                    committedStatus = Integer.valueOf(statusCode);
                    if (isBodyless) {
                        if (headOnly && upstreamCl >= 0) {
                            clientRespHeaders.set("Content-Length", String.valueOf(upstreamCl));
                        }
                        clientRespHeaders.set("Connection", "close");
                        responseStarted = true;
                        exchange.sendResponseHeaders(statusCode, -1L);
                    } else if (upstreamCl == 0L) {
                        clientRespHeaders.set("Content-Length", "0");
                        clientRespHeaders.set("Connection", "close");
                        responseStarted = true;
                        exchange.sendResponseHeaders(statusCode, -1L);
                    } else if (upstreamCl > 0L) {
                        clientRespHeaders.set("Connection", "close");
                        responseStarted = true;
                        exchange.sendResponseHeaders(statusCode, upstreamCl);
                        streamResponseBody(upResp.getBodyStream(), exchange.getResponseBody(),
                                config.getMaxResponseBodyBytes());
                    } else {
                        clientRespHeaders.set("Connection", "close");
                        responseStarted = true;
                        exchange.sendResponseHeaders(statusCode, 0L);
                        streamResponseBody(upResp.getBodyStream(), exchange.getResponseBody(),
                                config.getMaxResponseBodyBytes());
                    }

                    long latencyMs = (System.nanoTime() - startNs) / 1000000L;
                    logger.logAccess(
                            "INFO", method, rawRequestPath, routeKind, targetDisplay, committedStatus, latencyMs, null);
                } finally {
                    try {
                        upResp.close();
                    } catch (IOException ignored) {
                    }
                }
            } catch (HeaderFilter.ProxyHttpException e) {
                long latencyMs = (System.nanoTime() - startNs) / 1000000L;
                Integer statusOut = committedStatus;
                if (!responseStarted) {
                    sendJsonError(exchange, e.getStatusCode(), e.getReason(), e.getMessage(), headOnly);
                    statusOut = Integer.valueOf(e.getStatusCode());
                }
                logger.logAccess(
                        "WARN", method, rawRequestPath, routeKind, targetDisplay, statusOut, latencyMs, e.getMessage());
            } catch (SocketTimeoutException e) {
                long latencyMs = (System.nanoTime() - startNs) / 1000000L;
                String msg = "Target request timed out: " + e.getMessage();
                Integer statusOut = committedStatus;
                if (!responseStarted) {
                    sendJsonError(exchange, 504, "Gateway Timeout", msg, headOnly);
                    statusOut = Integer.valueOf(504);
                }
                logger.logAccess(
                        "ERROR", method, rawRequestPath, routeKind, targetDisplay, statusOut, latencyMs, msg);
            } catch (IOException e) {
                long latencyMs = (System.nanoTime() - startNs) / 1000000L;
                if (isClientDisconnect(e)) {
                    logger.logAccess(
                            "WARN", method, rawRequestPath, routeKind, targetDisplay, committedStatus,
                            latencyMs, "Client disconnected");
                } else {
                    String msg = "Failed to communicate with target: " + e.getMessage();
                    Integer statusOut = committedStatus;
                    if (!responseStarted) {
                        sendJsonError(exchange, 502, "Bad Gateway", msg, headOnly);
                        statusOut = Integer.valueOf(502);
                    }
                    logger.logAccess(
                            "ERROR", method, rawRequestPath, routeKind, targetDisplay, statusOut, latencyMs, msg);
                }
            } catch (Exception e) {
                long latencyMs = (System.nanoTime() - startNs) / 1000000L;
                String msg = "Internal proxy error: " + e.getMessage();
                Integer statusOut = committedStatus;
                if (!responseStarted) {
                    sendJsonError(exchange, 500, "Internal Server Error", msg, headOnly);
                    statusOut = Integer.valueOf(500);
                }
                logger.logAccess(
                        "ERROR", method, rawRequestPath, routeKind, targetDisplay, statusOut, latencyMs, msg);
            } finally {
                exchange.close();
            }
        }
    }

    private static List<HeaderFilter.HeaderEntry> flattenHeaders(Headers headers) {
        List<HeaderFilter.HeaderEntry> list = new ArrayList<HeaderFilter.HeaderEntry>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String name = entry.getKey();
            List<String> values = entry.getValue();
            if (values != null) {
                for (String val : values) {
                    list.add(new HeaderFilter.HeaderEntry(name, val));
                }
            }
        }
        return list;
    }

    private static void streamResponseBody(InputStream in, OutputStream out, long maxResponseBodyBytes)
            throws IOException {
        byte[] buf = new byte[STREAM_CHUNK_SIZE];
        long total = 0L;
        try {
            while (true) {
                int n = in.read(buf);
                if (n < 0) {
                    break;
                }
                if (n > 0) {
                    total += n;
                    if (maxResponseBodyBytes > 0 && total > maxResponseBodyBytes) {
                        throw new IOException("Upstream response exceeded max.response.body.bytes during streaming");
                    }
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
        } finally {
            out.close();
        }
    }

    private static void sendJsonError(
            HttpExchange exchange, int statusCode, String reason, String message, boolean headOnly) {
        byte[] payload = ("{\"error\":" + jsonEscape(reason)
                + ",\"code\":" + statusCode
                + ",\"message\":" + jsonEscape(message) + "}").getBytes(StandardCharsets.UTF_8);
        try {
            Headers h = exchange.getResponseHeaders();
            h.set("Content-Type", "application/json; charset=utf-8");
            h.set("Connection", "close");
            if (headOnly) {
                h.set("Content-Length", String.valueOf(payload.length));
                exchange.sendResponseHeaders(statusCode, -1L);
            } else {
                exchange.sendResponseHeaders(statusCode, payload.length);
                OutputStream os = exchange.getResponseBody();
                os.write(payload);
                os.flush();
                os.close();
            }
        } catch (IOException ignored) {
        }
    }

    private static String jsonEscape(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static boolean isClientDisconnect(IOException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String low = msg.toLowerCase(Locale.ROOT);
        return low.contains("broken pipe")
                || low.contains("connection reset by peer")
                || low.contains("stream is closed");
    }
}
