package com.debugproxy;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure JDK 8 Socket HTTP/1.1 client.
 * Supports all HTTP methods (including PATCH and body-bearing DELETE/OPTIONS/GET)
 * without header injection or restricted-header limitations.
 */
public final class SocketUpstreamClient implements UpstreamClient {

    private static final int STREAM_CHUNK_SIZE = 65536;
    private static final int MAX_LINE_BYTES = 16384;

    @Override
    public UpstreamResponse execute(UpstreamRequest req) throws IOException, HeaderFilter.ProxyHttpException {
        ProxyConfig.ParsedBaseUrl base = req.getTargetBase();
        final Socket socket = new Socket();
        boolean handOff = false;

        try {
            socket.connect(new InetSocketAddress(base.getHost(), base.getPort()), req.getConnectTimeoutMillis());
            socket.setSoTimeout(req.getReadTimeoutMillis());

            OutputStream rawOut = new BufferedOutputStream(socket.getOutputStream(), 16384);
            StringBuilder head = new StringBuilder();
            head.append(sanitizeHeaderToken(req.getMethod()))
                    .append(' ')
                    .append(sanitizeHeaderToken(req.getFinalTargetPath()))
                    .append(" HTTP/1.1\r\n");
            appendHeader(head, "Host", req.getOutgoingHost());
            appendHeader(head, "Connection", "close");
            appendHeader(head, HeaderFilter.LOOP_HEADER, req.getLoopHeaderValue());

            for (HeaderFilter.HeaderEntry entry : req.getHeaders()) {
                appendHeader(head, entry.getName(), entry.getValue());
            }

            HeaderFilter.FramingInfo framing = req.getFraming();
            if (framing.getMode() == HeaderFilter.BodyMode.FIXED) {
                appendHeader(head, "Content-Length", String.valueOf(framing.getContentLength()));
            } else if (framing.getMode() == HeaderFilter.BodyMode.CHUNKED) {
                appendHeader(head, "Transfer-Encoding", "chunked");
            }
            head.append("\r\n");

            rawOut.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));

            if (framing.getMode() == HeaderFilter.BodyMode.FIXED && framing.getContentLength() > 0) {
                copyFixed(req.getBodyStream(), rawOut, framing.getContentLength());
            } else if (framing.getMode() == HeaderFilter.BodyMode.CHUNKED) {
                copyChunked(req.getBodyStream(), rawOut, req.getMaxBodyBytes());
            }
            rawOut.flush();

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 16384);
            String statusLine;
            int statusCode;
            String reason;
            List<HeaderFilter.HeaderEntry> respHeaders;

            while (true) {
                statusLine = readAsciiLine(in);
                if (statusLine == null) {
                    throw new EOFException("Upstream closed connection before sending HTTP status line");
                }
                while (statusLine.isEmpty()) {
                    statusLine = readAsciiLine(in);
                    if (statusLine == null) {
                        throw new EOFException("Upstream closed connection before sending HTTP status line");
                    }
                }

                ParsedStatus parsedStatus = parseStatusLine(statusLine);
                statusCode = parsedStatus.code;
                reason = parsedStatus.reason;
                respHeaders = readHeaders(in);

                // Skip interim 100 Continue responses
                if (statusCode == 100) {
                    continue;
                }
                break;
            }

            boolean isBodyless = "HEAD".equalsIgnoreCase(req.getMethod())
                    || (statusCode >= 100 && statusCode < 200)
                    || HeaderFilter.BODYLESS_STATUS_CODES.contains(Integer.valueOf(statusCode));

            boolean isChunked = false;
            long upstreamCl = -1L;
            for (HeaderFilter.HeaderEntry entry : respHeaders) {
                String low = entry.getName().toLowerCase(Locale.ROOT);
                if ("transfer-encoding".equals(low)
                        && entry.getValue().toLowerCase(Locale.ROOT).contains("chunked")) {
                    isChunked = true;
                } else if ("content-length".equals(low) && HeaderFilter.isDigits(entry.getValue())) {
                    try {
                        upstreamCl = Long.parseLong(entry.getValue().trim());
                    } catch (NumberFormatException ignored) {
                        upstreamCl = -1L;
                    }
                }
            }

            if (isChunked) {
                upstreamCl = -1L;
            }

            InputStream bodyStream;
            if (isBodyless) {
                bodyStream = new ByteArrayInputStream(new byte[0]);
            } else if (isChunked) {
                bodyStream = new ChunkedResponseInputStream(in);
            } else if (upstreamCl >= 0) {
                bodyStream = new BoundedInputStream(in, upstreamCl);
            } else {
                bodyStream = in;
            }

            handOff = true;
            return new UpstreamResponse(statusCode, reason, respHeaders, upstreamCl, bodyStream, socket);
        } finally {
            if (!handOff) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String sanitizeHeaderToken(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\r', ' ').replace('\n', ' ');
    }

    private static void appendHeader(StringBuilder sb, String name, String value) {
        sb.append(sanitizeHeaderToken(name))
                .append(": ")
                .append(sanitizeHeaderToken(value))
                .append("\r\n");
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

    private static void copyChunked(InputStream in, OutputStream out, long maxBodyBytes)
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
                    throw new HeaderFilter.PayloadTooLargeException(maxBodyBytes);
                }
                byte[] hdr = (Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.US_ASCII);
                out.write(hdr);
                out.write(buf, 0, n);
                out.write('\r');
                out.write('\n');
                out.flush();
            }
        }
        out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        boolean anyRead = false;
        while ((b = in.read()) != -1) {
            anyRead = true;
            if (b == '\n') {
                break;
            }
            if (baos.size() >= MAX_LINE_BYTES) {
                throw new IOException("HTTP response line exceeds maximum length");
            }
            baos.write(b);
        }
        if (!anyRead && b == -1) {
            return null;
        }
        byte[] bytes = baos.toByteArray();
        int len = bytes.length;
        if (len > 0 && bytes[len - 1] == '\r') {
            len--;
        }
        return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
    }

    private static final class ParsedStatus {
        final int code;
        final String reason;

        ParsedStatus(int code, String reason) {
            this.code = code;
            this.reason = reason;
        }
    }

    private static ParsedStatus parseStatusLine(String line) throws IOException {
        if (!line.startsWith("HTTP/")) {
            throw new IOException("Invalid HTTP status line from upstream: " + line);
        }
        int sp1 = line.indexOf(' ');
        if (sp1 < 0) {
            throw new IOException("Malformed HTTP status line: " + line);
        }
        int sp2 = line.indexOf(' ', sp1 + 1);
        String codeStr = (sp2 < 0) ? line.substring(sp1 + 1) : line.substring(sp1 + 1, sp2);
        String reason = (sp2 < 0) ? "" : line.substring(sp2 + 1).trim();
        int code;
        try {
            code = Integer.parseInt(codeStr.trim());
        } catch (NumberFormatException e) {
            throw new IOException("Invalid HTTP status code: " + codeStr, e);
        }
        if (code < 100 || code > 599) {
            throw new IOException("HTTP status code out of range: " + code);
        }
        return new ParsedStatus(code, reason);
    }

    private static List<HeaderFilter.HeaderEntry> readHeaders(InputStream in) throws IOException {
        List<HeaderFilter.HeaderEntry> list = new ArrayList<HeaderFilter.HeaderEntry>();
        while (true) {
            String line = readAsciiLine(in);
            if (line == null || line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            list.add(new HeaderFilter.HeaderEntry(name, value));
        }
        return list;
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream delegate;
        private long remaining;

        BoundedInputStream(InputStream delegate, long length) {
            this.delegate = delegate;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = delegate.read();
            if (b != -1) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (remaining <= 0) {
                return -1;
            }
            int toRead = (int) Math.min((long) len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    private static final class ChunkedResponseInputStream extends InputStream {
        private final InputStream delegate;
        private long chunkRemaining = 0L;
        private boolean eof = false;

        ChunkedResponseInputStream(InputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int n = read(single, 0, 1);
            return (n <= 0) ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (eof) {
                return -1;
            }
            if (chunkRemaining == 0L) {
                if (!nextChunk()) {
                    return -1;
                }
            }
            int toRead = (int) Math.min((long) len, chunkRemaining);
            int n = delegate.read(b, off, toRead);
            if (n < 0) {
                throw new EOFException("Unexpected EOF inside upstream chunked response");
            }
            chunkRemaining -= n;
            if (chunkRemaining == 0L) {
                consumeCrlf();
            }
            return n;
        }

        private boolean nextChunk() throws IOException {
            String sizeLine = readAsciiLine(delegate);
            if (sizeLine == null) {
                throw new EOFException("Unexpected EOF reading chunk size from upstream");
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            if (hex.isEmpty()) {
                throw new IOException("Empty chunk size line from upstream");
            }
            long size;
            try {
                size = Long.parseLong(hex, 16);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid hex chunk size from upstream: " + hex, e);
            }
            if (size < 0) {
                throw new IOException("Negative chunk size from upstream");
            }
            if (size == 0L) {
                while (true) {
                    String trailer = readAsciiLine(delegate);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                }
                eof = true;
                return false;
            }
            chunkRemaining = size;
            return true;
        }

        private void consumeCrlf() throws IOException {
            int b1 = delegate.read();
            if (b1 == '\r') {
                int b2 = delegate.read();
                if (b2 != '\n') {
                    throw new IOException("Missing LF after CR in upstream chunk");
                }
            } else if (b1 != '\n') {
                throw new IOException("Missing CRLF after upstream chunk payload");
            }
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
