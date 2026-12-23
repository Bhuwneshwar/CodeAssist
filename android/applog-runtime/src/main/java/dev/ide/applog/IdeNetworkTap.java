package dev.ide.applog;

import java.io.IOException;
import java.net.CacheRequest;
import java.net.CacheResponse;
import java.net.ResponseCache;
import java.net.URI;
import java.net.URLConnection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process network inspection ring buffer inside `:applog-runtime`.
 * Uses a non-invasive {@link ResponseCache} observer (public Android API since API 1) plus OkHttp
 * HttpLoggingInterceptor log-line parsing so HTTP calls appear in the IDE without hidden API calls or MITM certs.
 */
final class IdeNetworkTap {

    private static final int MAX_ENTRIES = 200;
    private static final AtomicLong SEQ = new AtomicLong(1);
    private static final Object RING_LOCK = new Object();
    private static final Deque<Entry> ENTRIES = new ArrayDeque<Entry>(MAX_ENTRIES);
    private static final ConcurrentHashMap<String, PendingCall> IN_FLIGHT = new ConcurrentHashMap<String, PendingCall>();
    private static volatile boolean installed = false;

    static final class Entry {
        final long id;
        final long timestampMs;
        final String method;
        final String url;
        final int statusCode;
        final long durationMs;
        final String requestHeaders;
        final String responseHeaders;
        final String requestPreview;
        final String responsePreview;
        final String source;

        Entry(
            long id,
            long timestampMs,
            String method,
            String url,
            int statusCode,
            long durationMs,
            String requestHeaders,
            String responseHeaders,
            String requestPreview,
            String responsePreview,
            String source
        ) {
            this.id = id;
            this.timestampMs = timestampMs;
            this.method = method;
            this.url = url;
            this.statusCode = statusCode;
            this.durationMs = durationMs;
            this.requestHeaders = requestHeaders;
            this.responseHeaders = responseHeaders;
            this.requestPreview = requestPreview;
            this.responsePreview = responsePreview;
            this.source = source;
        }
    }

    private static final class PendingCall {
        final long startedAtMs;
        final String method;
        final String headers;

        PendingCall(long startedAtMs, String method, String headers) {
            this.startedAtMs = startedAtMs;
            this.method = method;
            this.headers = headers;
        }
    }

    private IdeNetworkTap() {}

    static synchronized void install() {
        if (installed) return;
        installed = true;
        try {
            final ResponseCache previous = ResponseCache.getDefault();
            ResponseCache.setDefault(new ResponseCache() {
                @Override
                public CacheResponse get(URI uri, String rqstMethod, Map<String, List<String>> rqstHeaders) throws IOException {
                    if (uri != null) {
                        IN_FLIGHT.put(uri.toString(), new PendingCall(
                            System.currentTimeMillis(),
                            rqstMethod != null ? rqstMethod : "GET",
                            formatHeaders(rqstHeaders)
                        ));
                    }
                    return previous != null ? previous.get(uri, rqstMethod, rqstHeaders) : null;
                }

                @Override
                public CacheRequest put(URI uri, URLConnection conn) throws IOException {
                    if (uri != null && conn != null) {
                        String key = uri.toString();
                        PendingCall start = IN_FLIGHT.remove(key);
                        long now = System.currentTimeMillis();
                        long duration = start != null ? Math.max(0L, now - start.startedAtMs) : 0L;
                        String method = start != null ? start.method : "GET";
                        String reqHdr = start != null ? start.headers : "";
                        Map<String, List<String>> resFields = null;
                        try { resFields = conn.getHeaderFields(); } catch (Throwable ignored) {}
                        int status = parseStatusFromHeaders(resFields);
                        record(method, key, status, duration, reqHdr, formatHeaders(resFields), "", "", "HttpURLConnection");
                    }
                    return previous != null ? previous.put(uri, conn) : null;
                }
            });
        } catch (Throwable ignored) {
        }
    }

    static void observeLogLine(String tag, String message) {
        if (!installed || message == null || message.length() < 8) return;
        String trimmed = message.trim();
        // Match standard OkHttp HttpLoggingInterceptor: "--> GET https://example.com/path"
        if (trimmed.startsWith("--> ")) {
            String rest = trimmed.substring(4).trim();
            int sp = rest.indexOf(' ');
            if (sp > 0) {
                String method = rest.substring(0, sp).trim();
                String url = rest.substring(sp + 1).trim();
                int trailing = url.indexOf(' ');
                if (trailing > 0) url = url.substring(0, trailing);
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    IN_FLIGHT.put("log:" + url, new PendingCall(System.currentTimeMillis(), method, tag != null ? tag : "OkHttp"));
                }
            }
            return;
        }
        // Match "<-- 200 OK https://example.com/path (45ms)" or "<-- HTTP FAILED: ..."
        if (trimmed.startsWith("<-- ")) {
            int httpIdx = trimmed.indexOf("http://");
            if (httpIdx < 0) httpIdx = trimmed.indexOf("https://");
            if (httpIdx > 4) {
                int spAfter = trimmed.indexOf(' ', httpIdx);
                String url = spAfter > httpIdx ? trimmed.substring(httpIdx, spAfter) : trimmed.substring(httpIdx);
                PendingCall start = IN_FLIGHT.remove("log:" + url);
                int status = 0;
                String codeToken = trimmed.substring(4).trim();
                int space = codeToken.indexOf(' ');
                if (space > 0) {
                    try { status = Integer.parseInt(codeToken.substring(0, space)); } catch (NumberFormatException ignored) {}
                }
                long dur = 0L;
                int paren = trimmed.lastIndexOf('(');
                int ms = trimmed.lastIndexOf("ms)");
                if (paren > 0 && ms > paren) {
                    try { dur = Long.parseLong(trimmed.substring(paren + 1, ms).trim()); } catch (NumberFormatException ignored) {}
                }
                if (dur == 0L && start != null) dur = Math.max(0L, System.currentTimeMillis() - start.startedAtMs);
                String method = start != null ? start.method : "HTTP";
                record(method, url, status, dur, "", trimmed, "", "", "OkHttp/Log");
            }
        }
    }

    static void record(
        String method,
        String url,
        int statusCode,
        long durationMs,
        String reqHeaders,
        String resHeaders,
        String reqPreview,
        String resPreview,
        String source
    ) {
        Entry e = new Entry(
            SEQ.getAndIncrement(),
            System.currentTimeMillis(),
            method != null ? method : "GET",
            url != null ? url : "",
            statusCode,
            durationMs,
            truncate(reqHeaders, 2048),
            truncate(resHeaders, 4096),
            truncate(reqPreview, 8192),
            truncate(resPreview, 8192),
            source != null ? source : "App"
        );
        synchronized (RING_LOCK) {
            if (ENTRIES.size() >= MAX_ENTRIES) ENTRIES.pollFirst();
            ENTRIES.addLast(e);
        }
    }

    static void clear() {
        synchronized (RING_LOCK) {
            ENTRIES.clear();
        }
        IN_FLIGHT.clear();
    }

    static String toJson() {
        List<Entry> copy;
        synchronized (RING_LOCK) {
            copy = new ArrayList<Entry>(ENTRIES);
        }
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"requests\":[");
        for (int i = copy.size() - 1; i >= 0; i--) {
            Entry e = copy.get(i);
            if (i < copy.size() - 1) sb.append(',');
            sb.append('{');
            MiniJson.appendKvLong(sb, "id", e.id, false);
            MiniJson.appendKvLong(sb, "ts", e.timestampMs, true);
            MiniJson.appendKv(sb, "method", e.method, true);
            MiniJson.appendKv(sb, "url", e.url, true);
            MiniJson.appendKvInt(sb, "status", e.statusCode, true);
            MiniJson.appendKvLong(sb, "durationMs", e.durationMs, true);
            MiniJson.appendKv(sb, "reqHeaders", e.requestHeaders, true);
            MiniJson.appendKv(sb, "resHeaders", e.responseHeaders, true);
            MiniJson.appendKv(sb, "reqBody", e.requestPreview, true);
            MiniJson.appendKv(sb, "resBody", e.responsePreview, true);
            MiniJson.appendKv(sb, "source", e.source, true);
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static int parseStatusFromHeaders(Map<String, List<String>> fields) {
        if (fields == null) return 0;
        List<String> statusLines = fields.get(null);
        if (statusLines == null || statusLines.isEmpty()) return 0;
        String line = statusLines.get(0);
        if (line == null) return 0;
        String[] parts = line.trim().split("\\s+");
        if (parts.length >= 2) {
            try { return Integer.parseInt(parts[1]); } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    private static String formatHeaders(Map<String, List<String>> fields) {
        if (fields == null || fields.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> entry : fields.entrySet()) {
            String k = entry.getKey();
            List<String> vals = entry.getValue();
            if (vals == null) continue;
            for (String v : vals) {
                if (sb.length() > 0) sb.append('\n');
                if (k != null) sb.append(k).append(": ");
                sb.append(v);
            }
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "\n…(truncated)";
    }
}
