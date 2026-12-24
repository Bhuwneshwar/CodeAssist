package dev.ide.applog;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Optional zero-ADB soft-debugger runtime inside `:applog-runtime` (pure Java 8, no lambdas).
 * Allows debug builds that call {@link #checkpoint(String, int)} or {@link #checkpoint(String, int, String)}
 * to hit breakpoints, inspect stack frames + locals, step, and resume directly over Binder with no Wireless ADB.
 * Completely inert (single volatile read) until breakpoints are registered or enabled from the IDE.
 */
public final class IdeSoftDebug {

    private static final long MAX_PAUSE_TIMEOUT_MS = 30_000L;
    private static final Object PAUSE_LOCK = new Object();
    private static final ConcurrentHashMap<String, Boolean> BREAKPOINTS = new ConcurrentHashMap<String, Boolean>();

    private static volatile boolean enabled = false;
    private static volatile boolean stepNext = false;
    private static volatile boolean paused = false;
    private static volatile String pausedFile = "";
    private static volatile int pausedLine = -1;
    private static volatile String pausedThread = "";
    private static volatile String pausedLocalsJson = "{}";
    private static volatile List<String> pausedFrames = new ArrayList<String>();

    private IdeSoftDebug() {}

    public static void checkpoint(String file, int line) {
        checkpoint(file, line, null);
    }

    public static void checkpoint(String file, int line, String localsJson) {
        if (!enabled) return;
        String normFile = normalizeFileKey(file);
        boolean hit = stepNext || matchesBreakpoint(normFile, line);
        if (!hit) return;

        stepNext = false;
        Thread cur = Thread.currentThread();
        StackTraceElement[] rawTrace = cur.getStackTrace();
        List<String> frames = new ArrayList<String>();
        for (int i = 0; i < rawTrace.length && frames.size() < 24; i++) {
            StackTraceElement el = rawTrace[i];
            if (el.getClassName().startsWith("dev.ide.applog.IdeSoftDebug")) continue;
            frames.add(el.getClassName() + "." + el.getMethodName() + "(" + el.getFileName() + ":" + el.getLineNumber() + ")");
        }

        synchronized (PAUSE_LOCK) {
            paused = true;
            pausedFile = file != null ? file : "";
            pausedLine = line;
            pausedThread = cur.getName();
            pausedLocalsJson = (localsJson != null && !localsJson.isEmpty()) ? localsJson : "{}";
            pausedFrames = frames;
            long deadline = System.currentTimeMillis() + MAX_PAUSE_TIMEOUT_MS;
            while (paused && enabled) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    paused = false;
                    break;
                }
                try {
                    PAUSE_LOCK.wait(Math.min(remaining, 1000L));
                } catch (InterruptedException ignored) {
                    paused = false;
                    break;
                }
            }
        }
    }

    static String setBreakpointsJson(String argJson) {
        Map<String, String> flat = MiniJson.parseFlatObject(argJson);
        String listRaw = flat.get("breakpoints");
        boolean enableFlag = !"false".equalsIgnoreCase(flat.get("enabled"));
        BREAKPOINTS.clear();
        if (listRaw != null && !listRaw.trim().isEmpty()) {
            String[] parts = listRaw.split(",");
            for (int i = 0; i < parts.length; i++) {
                String item = parts[i].trim();
                if (!item.isEmpty()) {
                    BREAKPOINTS.put(normalizeBpEntry(item), Boolean.TRUE);
                }
            }
        }
        enabled = enableFlag && (!BREAKPOINTS.isEmpty() || stepNext);
        if (!enabled) {
            resumeInternal(false);
        }
        return getStateJson();
    }

    static String resumeJson(String argJson) {
        Map<String, String> flat = MiniJson.parseFlatObject(argJson);
        boolean step = "true".equalsIgnoreCase(flat.get("step"));
        resumeInternal(step);
        return getStateJson();
    }

    static void resumeInternal(boolean step) {
        stepNext = step;
        if (step) enabled = true;
        synchronized (PAUSE_LOCK) {
            paused = false;
            PAUSE_LOCK.notifyAll();
        }
    }

    static String getStateJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        MiniJson.appendKvBool(sb, "enabled", enabled, false);
        MiniJson.appendKvBool(sb, "paused", paused, true);
        MiniJson.appendKv(sb, "file", pausedFile, true);
        MiniJson.appendKvInt(sb, "line", pausedLine, true);
        MiniJson.appendKv(sb, "thread", pausedThread, true);
        MiniJson.appendKvInt(sb, "breakpointCount", BREAKPOINTS.size(), true);
        sb.append(",\"locals\":").append(pausedLocalsJson != null && !pausedLocalsJson.isEmpty() ? pausedLocalsJson : "{}");
        sb.append(",\"frames\":[");
        List<String> snap;
        synchronized (PAUSE_LOCK) {
            snap = new ArrayList<String>(pausedFrames);
        }
        for (int i = 0; i < snap.size(); i++) {
            if (i > 0) sb.append(',');
            MiniJson.appendString(sb, snap.get(i));
        }
        sb.append("]}");
        return sb.toString();
    }

    private static boolean matchesBreakpoint(String normFile, int line) {
        if (BREAKPOINTS.containsKey(normFile + ":" + line)) return true;
        int slash = normFile.lastIndexOf('/');
        String base = slash >= 0 ? normFile.substring(slash + 1) : normFile;
        return BREAKPOINTS.containsKey(base + ":" + line);
    }

    private static String normalizeBpEntry(String entry) {
        int colon = entry.lastIndexOf(':');
        if (colon <= 0) return normalizeFileKey(entry);
        return normalizeFileKey(entry.substring(0, colon)) + ":" + entry.substring(colon + 1).trim();
    }

    private static String normalizeFileKey(String raw) {
        if (raw == null) return "";
        return raw.replace('\\', '/').trim();
    }
}
