package com.debugproxy;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Thread-safe access and error logger with sensitive parameter redaction and CRLF sanitization.
 */
public final class ProxyLogger {

    private static final Set<String> SENSITIVE_QUERY_KEYS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList(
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
                    "sid")));

    private final Object lock = new Object();
    private final PrintWriter fileWriter;

    public ProxyLogger(String logFile) throws IOException {
        if (logFile != null && !logFile.trim().isEmpty()) {
            File target = new File(logFile.trim());
            File parent = target.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.isDirectory()) {
                if (!parent.mkdirs() && !parent.isDirectory()) {
                    throw new IOException("Could not create log directory: " + parent.getAbsolutePath());
                }
            }
            this.fileWriter = new PrintWriter(
                    new OutputStreamWriter(new FileOutputStream(target, true), StandardCharsets.UTF_8), true);
        } else {
            this.fileWriter = null;
        }
    }

    public static String sanitizeLogValue(String val) {
        if (val == null) {
            return "";
        }
        return val.replace('\r', ' ').replace('\n', ' ');
    }

    public static String sanitizePathForLog(String rawTarget) {
        if (rawTarget == null || rawTarget.isEmpty()) {
            return "/";
        }
        int qIdx = rawTarget.indexOf('?');
        if (qIdx < 0) {
            return sanitizeLogValue(rawTarget);
        }
        String pathPart = rawTarget.substring(0, qIdx);
        String queryPart = rawTarget.substring(qIdx + 1);
        String[] pairs = queryPart.split("&", -1);
        StringBuilder sb = new StringBuilder(pathPart).append('?');
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                sb.append('&');
            }
            String pair = pairs[i];
            int eqIdx = pair.indexOf('=');
            if (eqIdx >= 0) {
                String k = pair.substring(0, eqIdx);
                String v = pair.substring(eqIdx + 1);
                String decodedKey;
                try {
                    decodedKey = URLDecoder.decode(k, "UTF-8").trim().toLowerCase(Locale.ROOT);
                } catch (UnsupportedEncodingException e) {
                    decodedKey = k.trim().toLowerCase(Locale.ROOT);
                } catch (IllegalArgumentException e) {
                    decodedKey = k.trim().toLowerCase(Locale.ROOT);
                }
                if (SENSITIVE_QUERY_KEYS.contains(decodedKey)) {
                    sb.append(k).append("=***");
                } else {
                    sb.append(k).append('=').append(v);
                }
            } else {
                sb.append(pair);
            }
        }
        return sanitizeLogValue(sb.toString());
    }

    public void log(String level, String message) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.ROOT);
        String ts = fmt.format(new Date());
        String line = ts + " [" + level + "] " + sanitizeLogValue(message);
        synchronized (lock) {
            System.out.println(line);
            System.out.flush();
            if (fileWriter != null) {
                fileWriter.println(line);
                fileWriter.flush();
            }
        }
    }

    public void info(String message) {
        log("INFO", message);
    }

    public void warn(String message) {
        log("WARN", message);
    }

    public void error(String message) {
        log("ERROR", message);
    }

    public void logAccess(
            String level,
            String method,
            String rawPath,
            String routeKind,
            String targetUrl,
            Integer status,
            long latencyMs,
            String errorMsg) {
        StringBuilder sb = new StringBuilder();
        sb.append("method=").append(sanitizeLogValue(method));
        sb.append(" path=").append(sanitizePathForLog(rawPath));
        sb.append(" route=").append(routeKind);
        sb.append(" target=").append(targetUrl != null ? sanitizePathForLog(targetUrl) : "-");
        sb.append(" status=").append(status != null ? String.valueOf(status.intValue()) : "-");
        sb.append(" latency_ms=").append(latencyMs);
        if (errorMsg != null && !errorMsg.isEmpty()) {
            sb.append(" error=").append(sanitizeLogValue(errorMsg));
        }
        log(level, sb.toString());
    }

    public void close() {
        synchronized (lock) {
            if (fileWriter != null) {
                fileWriter.close();
            }
        }
    }
}
