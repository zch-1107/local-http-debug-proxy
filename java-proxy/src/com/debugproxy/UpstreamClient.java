package com.debugproxy;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * Abstraction for forwarding an HTTP request to a local or upstream HTTP server.
 */
public interface UpstreamClient {

    final class UpstreamRequest {
        private final String method;
        private final ProxyConfig.ParsedBaseUrl targetBase;
        private final String finalTargetPath;
        private final String outgoingHost;
        private final String loopHeaderValue;
        private final List<HeaderFilter.HeaderEntry> headers;
        private final HeaderFilter.FramingInfo framing;
        private final InputStream bodyStream;
        private final int connectTimeoutMillis;
        private final int readTimeoutMillis;
        private final long maxBodyBytes;

        public UpstreamRequest(
                String method,
                ProxyConfig.ParsedBaseUrl targetBase,
                String finalTargetPath,
                String outgoingHost,
                String loopHeaderValue,
                List<HeaderFilter.HeaderEntry> headers,
                HeaderFilter.FramingInfo framing,
                InputStream bodyStream,
                int connectTimeoutMillis,
                int readTimeoutMillis,
                long maxBodyBytes) {
            this.method = method;
            this.targetBase = targetBase;
            this.finalTargetPath = finalTargetPath;
            this.outgoingHost = outgoingHost;
            this.loopHeaderValue = loopHeaderValue;
            this.headers = headers;
            this.framing = framing;
            this.bodyStream = bodyStream;
            this.connectTimeoutMillis = connectTimeoutMillis;
            this.readTimeoutMillis = readTimeoutMillis;
            this.maxBodyBytes = maxBodyBytes;
        }

        public String getMethod() {
            return method;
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

        public String getLoopHeaderValue() {
            return loopHeaderValue;
        }

        public List<HeaderFilter.HeaderEntry> getHeaders() {
            return headers;
        }

        public HeaderFilter.FramingInfo getFraming() {
            return framing;
        }

        public InputStream getBodyStream() {
            return bodyStream;
        }

        public int getConnectTimeoutMillis() {
            return connectTimeoutMillis;
        }

        public int getReadTimeoutMillis() {
            return readTimeoutMillis;
        }

        public long getMaxBodyBytes() {
            return maxBodyBytes;
        }
    }

    final class UpstreamResponse implements Closeable {
        private final int statusCode;
        private final String reason;
        private final List<HeaderFilter.HeaderEntry> headers;
        private final long contentLength;
        private final InputStream bodyStream;
        private final Closeable resource;

        public UpstreamResponse(
                int statusCode,
                String reason,
                List<HeaderFilter.HeaderEntry> headers,
                long contentLength,
                InputStream bodyStream,
                Closeable resource) {
            this.statusCode = statusCode;
            this.reason = reason;
            this.headers = headers;
            this.contentLength = contentLength;
            this.bodyStream = bodyStream;
            this.resource = resource;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public String getReason() {
            return reason;
        }

        public List<HeaderFilter.HeaderEntry> getHeaders() {
            return headers;
        }

        public long getContentLength() {
            return contentLength;
        }

        public InputStream getBodyStream() {
            return bodyStream;
        }

        @Override
        public void close() throws IOException {
            IOException first = null;
            if (bodyStream != null) {
                try {
                    bodyStream.close();
                } catch (IOException e) {
                    first = e;
                }
            }
            if (resource != null) {
                try {
                    resource.close();
                } catch (IOException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            if (first != null) {
                throw first;
            }
        }
    }

    UpstreamResponse execute(UpstreamRequest request) throws IOException, HeaderFilter.ProxyHttpException;
}
