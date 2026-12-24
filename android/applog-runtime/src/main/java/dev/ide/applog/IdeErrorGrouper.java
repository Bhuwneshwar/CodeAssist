package dev.ide.applog;

/**
 * Groups consecutive {@code System.err} stack-trace lines into a single structured {@code NON_FATAL} error event
 * so {@code e.printStackTrace()} appears as one inspectable error instead of dozens of split lines.
 * Pure Java 8 with zero Android dependencies.
 */
final class IdeErrorGrouper {

    interface Callback {
        void onErrorGrouped(String exceptionClass, String message, String stackTrace, long timestampMs);
    }

    private static final int MAX_LINES = 120;
    private static final int MAX_CHARS = 16 * 1024;
    private static final long IDLE_FLUSH_MS = 1_200L;

    private final Callback callback;
    private final Object lock = new Object();

    private boolean active = false;
    private boolean hasFrame = false;
    private long startTs = 0L;
    private long lastLineTs = 0L;
    private int lineCount = 0;
    private String exceptionClass = "";
    private String message = "";
    private final StringBuilder buffer = new StringBuilder(1024);

    IdeErrorGrouper(Callback callback) {
        this.callback = callback;
    }

    void feedLine(String line, long nowMs) {
        if (line == null) return;
        String emitClass = null;
        String emitMsg = null;
        String emitTrace = null;
        long emitTs = 0L;

        synchronized (lock) {
            if (active) {
                if (isContinuationLine(line) && lineCount < MAX_LINES && buffer.length() + line.length() < MAX_CHARS) {
                    buffer.append('\n').append(line);
                    lineCount++;
                    lastLineTs = nowMs;
                    if (isStackFrameLine(line)) hasFrame = true;
                    return;
                }
                if (hasFrame) {
                    emitClass = exceptionClass;
                    emitMsg = message;
                    emitTrace = buffer.toString();
                    emitTs = startTs;
                }
                resetLocked();
            }

            if (isExceptionHeader(line)) {
                startLocked(line, nowMs);
            }
        }

        if (emitTrace != null && callback != null) {
            callback.onErrorGrouped(emitClass, emitMsg, emitTrace, emitTs);
        }
    }

    void flushIfIdle(long nowMs) {
        String emitClass = null;
        String emitMsg = null;
        String emitTrace = null;
        long emitTs = 0L;
        synchronized (lock) {
            if (!active || (nowMs - lastLineTs) < IDLE_FLUSH_MS) return;
            if (hasFrame) {
                emitClass = exceptionClass;
                emitMsg = message;
                emitTrace = buffer.toString();
                emitTs = startTs;
            }
            resetLocked();
        }
        if (emitTrace != null && callback != null) {
            callback.onErrorGrouped(emitClass, emitMsg, emitTrace, emitTs);
        }
    }

    boolean hasPending() {
        synchronized (lock) {
            return active;
        }
    }

    private void startLocked(String header, long nowMs) {
        active = true;
        hasFrame = false;
        startTs = nowMs;
        lastLineTs = nowMs;
        lineCount = 1;
        buffer.setLength(0);
        buffer.append(header);
        parseHeader(header);
    }

    private void resetLocked() {
        active = false;
        hasFrame = false;
        startTs = 0L;
        lastLineTs = 0L;
        lineCount = 0;
        exceptionClass = "";
        message = "";
        buffer.setLength(0);
    }

    private void parseHeader(String line) {
        String trimmed = line.trim();
        if (trimmed.startsWith("Exception in thread ")) {
            int quote1 = trimmed.indexOf('"');
            int quote2 = quote1 >= 0 ? trimmed.indexOf('"', quote1 + 1) : -1;
            if (quote2 > quote1 && quote2 + 2 < trimmed.length()) {
                trimmed = trimmed.substring(quote2 + 1).trim();
            }
        }
        int colon = trimmed.indexOf(':');
        if (colon > 0) {
            exceptionClass = trimmed.substring(0, colon).trim();
            message = trimmed.substring(colon + 1).trim();
        } else {
            exceptionClass = trimmed;
            message = "";
        }
    }

    private static boolean isExceptionHeader(String line) {
        String t = line.trim();
        if (t.length() < 5) return false;
        if (t.startsWith("Exception in thread ")) return true;
        int colon = t.indexOf(':');
        String head = colon > 0 ? t.substring(0, colon).trim() : t;
        if (head.indexOf(' ') >= 0) return false;
        return head.endsWith("Exception") || head.endsWith("Error") || head.endsWith("Throwable");
    }

    private static boolean isStackFrameLine(String line) {
        String t = line.trim();
        return t.startsWith("at ") && t.indexOf('(') > 3 && t.indexOf(')') > 4;
    }

    private static boolean isContinuationLine(String line) {
        String t = line.trim();
        if (t.length() == 0) return false;
        if (isStackFrameLine(line)) return true;
        if (t.startsWith("Caused by:")) return true;
        if (t.startsWith("Suppressed:")) return true;
        if (t.startsWith("... ") && t.endsWith(" more")) return true;
        return false;
    }
}
