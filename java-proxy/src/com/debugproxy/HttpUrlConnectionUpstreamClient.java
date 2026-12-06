package com.debugproxy;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * JDK 8 HttpURLConnection-based upstream client.
 * Requires sun.net.http.allowRestrictedHeaders=true to allow explicit Host header forwarding.
 */
public final class HttpUrlConnectionUpstreamClient implements UpstreamClient {

    private static final int STREAM_CHUNK_SIZE = 65536;

    @Override
    public UpstreamResponse execute(UpstreamRequest req) throws IOException, HeaderFilter.ProxyHttpException {
        ProxyConfig.ParsedBaseUrl base = req.getTargetBase();
        URL url = new URL("http", base.getHost(), base.getPort(), req.getFinalTargetPath());
        final HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);

        boolean handOff = false;
        try {
            conn.setRequestMethod(req.getMethod());
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(req.getConnectTimeoutMillis());
            conn.setReadTimeout(req.getReadTimeoutMillis());

            conn.setRequestProperty("Host", req.getOutgoingHost());
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty(HeaderFilter.LOOP_HEADER, req.getLoopHeaderValue());

            for (HeaderFilter.HeaderEntry h : req.getHeaders()) {
                conn.addRequestProperty(h.getName(), h.getValue());
            }

            HeaderFilter.FramingInfo framing = req.getFraming();
            String method = req.getMethod();
            if (framing.getMode() == HeaderFilter.BodyMode.FIXED) {
                long cl = framing.getContentLength();
                if (cl > 0 || (cl == 0 && ("POST".equals(method) || "PUT".equals(method)))) {
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(cl);
                    OutputStream os = conn.getOutputStream();
                    if (cl > 0) {
                        copyFixed(req.getBodyStream(), os, cl);
                    }
                    os.flush();
                    os.close();
                }
            } else if (framing.getMode() == HeaderFilter.BodyMode.CHUNKED) {
                conn.setDoOutput(true);
                conn.setChunkedStreamingMode(8192);
                OutputStream os = conn.getOutputStream();
                copyChunkedWithLimit(req.getBodyStream(), os, req.getMaxBodyBytes(), conn);
                os.flush();
                os.close();
            }

            int status = conn.getResponseCode();
            String reason = conn.getResponseMessage();
            List<HeaderFilter.HeaderEntry> respHeaders = new ArrayList<HeaderFilter.HeaderEntry>();
            boolean isChunked = false;
            long contentLength = -1L;

            for (int i = 1; ; i++) {
                String key = conn.getHeaderFieldKey(i);
                String val = conn.getHeaderField(i);
                if (key == null && val == null) {
                    break;
                }
                if (key != null && val != null) {
                    respHeaders.add(new HeaderFilter.HeaderEntry(key, val));
                    if ("transfer-encoding".equalsIgnoreCase(key)
                            && val.toLowerCase().contains("chunked")) {
                        isChunked = true;
                    } else if ("content-length".equalsIgnoreCase(key) && HeaderFilter.isDigits(val)) {
                        try {
                            contentLength = Long.parseLong(val.trim());
                        } catch (NumberFormatException ignored) {
                            contentLength = -1L;
                        }
                    }
                }
            }

            if (isChunked) {
                contentLength = -1L;
            }

            InputStream bodyStream;
            if (status >= 400) {
                bodyStream = conn.getErrorStream();
                if (bodyStream == null) {
                    bodyStream = new ByteArrayInputStream(new byte[0]);
                }
            } else {
                bodyStream = conn.getInputStream();
                if (bodyStream == null) {
                    bodyStream = new ByteArrayInputStream(new byte[0]);
                }
            }

            Closeable closeable = new Closeable() {
                @Override
                public void close() {
                    conn.disconnect();
                }
            };
            handOff = true;
            return new UpstreamResponse(status, reason, respHeaders, contentLength, bodyStream, closeable);
        } finally {
            if (!handOff) {
                conn.disconnect();
            }
        }
    }

    private static void copyFixed(InputStream in, OutputStream out, long expectedLen)
            throws IOException, HeaderFilter.ProxyHttpException {
        byte[] buf = new byte[STREAM_CHUNK_SIZE];
        long remaining = expectedLen;
        while (remaining > 0) {
            int toRead = (int) Math.min((long) buf.length, remaining);
            int n = in.read(buf, 0, toRead);
            if (n < 0) {
                throw new HeaderFilter.ProxyHttpException(
                        400, "Bad Request", "Unexpected EOF reading request body");
            }
            if (n > 0) {
                out.write(buf, 0, n);
                remaining -= n;
            }
        }
    }

    private static void copyChunkedWithLimit(
            InputStream in, OutputStream out, long maxBodyBytes, HttpURLConnection conn)
            throws IOException, HeaderFilter.ProxyHttpException {
        byte[] buf = new byte[STREAM_CHUNK_SIZE];
        long total = 0L;
        while (true) {
            int n = in.read(buf);
            if (n < 0) {
                break;
            }
            if (n > 0) {
                total += n;
                if (maxBodyBytes > 0 && total > maxBodyBytes) {
                    conn.disconnect();
                    throw new HeaderFilter.PayloadTooLargeException(maxBodyBytes);
                }
                out.write(buf, 0, n);
            }
        }
    }
}
