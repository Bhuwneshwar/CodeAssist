package dev.ide.applog;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The injected, in-process log bridge. Runs entirely inside the built (debug) app and forwards its logs to
 * the IDE over <b>Binder</b>. A raw {@code LocalSocket} can't be used: on modern Android SELinux denies one
 * untrusted app connecting to another's abstract/local socket ({@code avc: denied { connectto }}), and the
 * IDE and the built app are separate untrusted apps. Binder is the sanctioned cross-app channel. The IDE hosts
 * an exported service resolvable by the {@link #SINK_ACTION} intent; this bridge resolves + binds it and pushes
 * batches of log frames through {@link #TXN_SUBMIT}. The IDE renders what arrives in a live "Logcat" console tab.
 *
 * <p>Sources of log lines, in order of richness:
 * <ol>
 *   <li><b>logcat of this app's own PID</b> — captures every {@code android.util.Log.*} call. An app can read
 *       its OWN logs via {@code logcat} with no permission (since Android 4.1); this may still be blocked by
 *       SELinux on some devices, so it is best-effort.</li>
 *   <li><b>System.out / System.err</b> — tee'd so {@code println} output is forwarded even when logcat is
 *       unavailable (and de-duplicated against logcat, which also mirrors these).</li>
 *   <li><b>Uncaught exceptions</b> — a handler that forwards the crash stack trace, then delegates to the
 *       previously-installed handler so the app still crashes normally.</li>
 * </ol>
 *
 * <p><b>Wire payload</b> (must stay in sync with the IDE-side {@code AppLogWire} in {@code :ide-core}): each
 * submitted frame is a tab-separated string with a leading kind field:
 * <pre>
 *   H \t &lt;protocolVersion&gt; \t &lt;packageName&gt; \t &lt;pid&gt; \t &lt;token&gt;              (one HELLO per connection)
 *   L \t &lt;timestampMs&gt; \t &lt;pid&gt; \t &lt;tid&gt; \t &lt;level&gt; \t &lt;tag&gt; \t &lt;message&gt;   (each LOG record)
 * </pre>
 * The {@code message} is the remainder after the sixth tab and may itself contain tabs and newlines. Frames are
 * carried as a {@code String[]} in the Binder transaction (no length-prefix framing) rather than a byte stream.
 */
public final class IdeLogBridge {

    // --- transport (Binder) — keep in sync with ide-core AppLogWire -------------------------------
    /** Intent action the IDE's exported log-sink service is resolvable by. */
    public static final String SINK_ACTION = "dev.ide.applog.SINK";
    /** Interface token written into the submit transaction's Parcel. */
    public static final String BINDER_DESCRIPTOR = "dev.ide.applog.IAppLogSink";
    /** Submit transaction code ({@code IBinder.FIRST_CALL_TRANSACTION}): a batch of wire payloads. */
    public static final int TXN_SUBMIT = 1;
    /** Register transaction code: passes the target app's bidirectional App Inspector agent IBinder. */
    public static final int TXN_REGISTER_AGENT = 2;
    /** Synchronous crash submission: persists the crash on the IDE side before the dying process exits. */
    public static final int TXN_SUBMIT_CRASH = 3;
    /** Intent action opening the IDE directly on the Crashes tab from the debug-only IdeCrashActivity. */
    public static final String OPEN_CRASH_ACTION = "dev.ide.applog.OPEN_CRASH";
    /** Intent extra carrying the crash JSON payload. */
    public static final String EXTRA_CRASH_JSON = "dev.ide.applog.extra.CRASH_JSON";
    /** Intent extra carrying the crashing debug app's package name. */
    public static final String EXTRA_PACKAGE_NAME = "dev.ide.applog.extra.PACKAGE_NAME";
    /** Wire protocol version, bumped on any framing change. */
    public static final int PROTOCOL_VERSION = 1;

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String SELF_TAG = "IdeLogBridge";
    /** logcat tags the tee/handler already forward — skip them from logcat to avoid duplicate records. */
    private static final String TAG_SYSTEM_OUT = "System.out";
    private static final String TAG_SYSTEM_ERR = "System.err";
    private static final String TAG_ANDROID_RUNTIME = "AndroidRuntime";

    /** Bounded so a flood while the IDE is not listening can never OOM the host app (drop-oldest). */
    private static final int QUEUE_CAPACITY = 4096;
    /** Max frames coalesced into one submit transaction (keeps each Binder payload well under the 1 MiB limit). */
    private static final int SUBMIT_BATCH_MAX = 256;
    /** Crashes occurring before first Activity resume or within this startup window are tagged LAUNCH_CRASH. */
    private static final long LAUNCH_CRASH_WINDOW_MS = 5_000L;
    private static final int MAX_BREADCRUMBS = 50;
    private static final int MAX_BREADCRUMB_CHARS = 240;
    private static final int MAX_STACK_TRACE_CHARS = 36_000;
    private static final int MAX_MESSAGE_CHARS = 2_000;
    private static final int MAX_ANR_TRACE_BYTES = 32 * 1024;
    /** ApplicationExitInfo reason constants (API 30+), kept numeric for Android 4.1 stub-jar compilation. */
    private static final int EXIT_REASON_LOW_MEMORY = 3;
    private static final int EXIT_REASON_CRASH = 4;
    private static final int EXIT_REASON_CRASH_NATIVE = 5;
    private static final int EXIT_REASON_ANR = 6;
    private static final int EXIT_REASON_INIT_FAILURE = 7;

    private static volatile boolean started = false;

    private final String packageName;
    private final int pid;
    private final String token;
    private final long processStartMs = System.currentTimeMillis();
    private final AtomicInteger crashSeq = new AtomicInteger(0);
    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<String>(QUEUE_CAPACITY);

    private final Object breadcrumbLock = new Object();
    private final String[] breadcrumbs = new String[MAX_BREADCRUMBS];
    private int breadcrumbCursor = 0;
    private int breadcrumbCount = 0;

    private final Object replayLock = new Object();
    private volatile boolean firstActivityResumed = false;
    private IdeCrashStore crashStore;
    private IdeErrorGrouper errorGrouper;

    private Context appContext;
    private final Object bindLock = new Object();
    /** The IDE's sink binder once bound; null before bind / after the binding drops. */
    private volatile IBinder sink;
    /** Whether the binding was registered. False means the IDE is not installed or not visible: nothing will come. */
    private volatile boolean bound;
    private IdeInspectorAgent inspectorAgent;

    private IdeLogBridge(String packageName, int pid, String token) {
        this.packageName = packageName;
        this.pid = pid;
        this.token = token;
    }

    /** Boot the bridge once per process. Safe to call again (no-op after the first). */
    public static synchronized void start(Context context) {
        if (started) return;
        started = true;
        String pkg = context != null ? context.getPackageName() : "";
        // A per-run token can be supplied later (hardening); empty is fine — the IDE accepts an empty token.
        String tok = System.getProperty("dev.ide.applog.token", "");
        // Fully-qualified: java.lang.Process (the logcat subprocess) is used below, so we don't import android.os.Process.
        IdeLogBridge bridge = new IdeLogBridge(pkg != null ? pkg : "", android.os.Process.myPid(), tok != null ? tok : "");
        bridge.appContext = context != null ? context.getApplicationContext() : null;
        if (bridge.appContext == null) bridge.appContext = context;
        bridge.crashStore = new IdeCrashStore(bridge.appContext);
        bridge.errorGrouper = new IdeErrorGrouper(bridge.newGroupedErrorCallback());
        if (bridge.appContext != null) {
            bridge.inspectorAgent = new IdeInspectorAgent(bridge.appContext, bridge.packageName, bridge.pid);
            bridge.registerActivityTracking();
        }
        bridge.launch();
    }

    /** Public helper allowing debug apps / libraries to explicitly log an HTTP event into the Network Inspector. */
    public static void recordNetwork(
        String method,
        String url,
        int statusCode,
        long durationMs,
        String reqHeaders,
        String resHeaders,
        String reqPreview,
        String resPreview
    ) {
        IdeNetworkTap.record(method, url, statusCode, durationMs, reqHeaders, resHeaders, reqPreview, resPreview, "App");
    }

    private void registerActivityTracking() {
        if (!(appContext instanceof Application) || inspectorAgent == null) return;
        final IdeInspectorAgent agent = inspectorAgent;
        ((Application) appContext).registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, Bundle b) { agent.setResumedActivity(a); }
            @Override public void onActivityStarted(Activity a) { agent.setResumedActivity(a); }
            @Override public void onActivityResumed(Activity a) {
                firstActivityResumed = true;
                agent.setResumedActivity(a);
            }
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle outState) {}
            @Override public void onActivityDestroyed(Activity a) { agent.clearResumedActivity(a); }
        });
    }

    private void launch() {
        // Bind to the IDE's sink service (async; onServiceConnected wakes the sender). No socket, no retry spin.
        bindToIde();
        // The single writer: waits for the binding, then drains the queue to the IDE, reconnecting on drop.
        Thread sender = new Thread(new Runnable() {
            @Override public void run() { runSender(); }
        }, "ide-applog-sender");
        sender.setDaemon(true);
        sender.start();

        // Crashes: always captured here (most important, most reliable), then delegated so the app still dies.
        installUncaughtHandler();
        // println output: tee'd so it survives even when logcat is blocked; logcat's own mirror of these is
        // filtered out below to avoid duplicates.
        installStdioTees();
        // android.util.Log.*: best-effort via reading our own PID's logcat.
        startLogcatReader();
        // API 30+: read prior ANR / native crash / OOM / init-failure exit reasons with zero ADB / permissions.
        startHistoricalExitCollector();
    }

    /**
     * Resolve the IDE's exported sink service by [SINK_ACTION] and bind to it. A missing/invisible IDE (the
     * service isn't installed, or package visibility wasn't granted) simply leaves the bridge unbound — no
     * retries, no log spam.
     *
     * Bound WITHOUT {@code BIND_AUTO_CREATE}: the binding attaches only while the IDE is running (it keeps its own
     * sink created while a project watches for logs), and is delivered whenever the IDE comes back. Auto-create
     * made this app cold-start the whole IDE process when the system had killed it in the background, and that
     * start, made on behalf of a foreground app, has 20 s before Android calls it an ANR — on a slow phone it
     * took longer (Play: "Executing service ... AppLogSinkService"). A started IDE with no project open would drop
     * every frame anyway.
     */
    private void bindToIde() {
        if (appContext == null) return;
        try {
            Intent intent = new Intent(SINK_ACTION);
            ResolveInfo ri = appContext.getPackageManager().resolveService(intent, 0);
            if (ri == null || ri.serviceInfo == null) return; // IDE not installed / not visible to this app
            intent.setComponent(new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name));
            ServiceConnection conn = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                    synchronized (bindLock) { sink = binder; bindLock.notifyAll(); }
                }
                @Override public void onServiceDisconnected(ComponentName name) {
                    synchronized (bindLock) { sink = null; }
                }
            };
            bound = appContext.bindService(intent, conn, 0);
        } catch (Throwable ignored) {
            // Can't bind (service gone, security, older-API quirk) — the bridge stays dark, the app is unaffected.
        }
    }

    // --- producers -------------------------------------------------------------------------------

    private void installUncaughtHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                boolean launchedCrashScreen = false;
                try {
                    long now = System.currentTimeMillis();
                    long prevCrashTs = crashStore != null ? crashStore.readLastJavaCrashTs() : 0L;
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    PrintStream ps = new PrintStream(bos, true, "UTF-8");
                    ps.print("FATAL EXCEPTION: " + t.getName() + "\n");
                    e.printStackTrace(ps);
                    ps.flush();
                    String trace = truncate(new String(bos.toByteArray(), UTF8), MAX_STACK_TRACE_CHARS);
                    boolean isLaunchCrash = !firstActivityResumed || (now - processStartMs) < LAUNCH_CRASH_WINDOW_MS;
                    String crashId = now + "_" + pid + "_" + crashSeq.incrementAndGet();
                    String kind = isLaunchCrash ? "LAUNCH_CRASH" : "CRASH";
                    String excClass = e != null ? e.getClass().getName() : "java.lang.Throwable";
                    String excMsg = e != null && e.getMessage() != null ? truncate(e.getMessage(), MAX_MESSAGE_CHARS) : "";
                    String json = buildCrashJson(
                        crashId,
                        kind,
                        now,
                        pid,
                        t != null ? t.getName() : "",
                        isLaunchCrash,
                        inspectorAgent != null ? inspectorAgent.getResumedActivityName() : "",
                        excClass,
                        excMsg,
                        trace,
                        snapshotBreadcrumbs(),
                        false
                    );
                    if (crashStore != null) {
                        crashStore.writeLastJavaCrashTsSync(now);
                        // Persist FIRST so the crash survives even if Binder is not bound or IDE is closed.
                        crashStore.save(crashId, json);
                    }
                    // Deliver synchronously before the process exits; delete on ACK so it won't replay twice.
                    IBinder b = sink;
                    if (b != null && submitCrashSync(b, json)) {
                        if (crashStore != null) crashStore.delete(crashId);
                    }
                    log(now, t != null ? (int) t.getId() : pid, 'E', TAG_ANDROID_RUNTIME, trace);
                    boolean allowCrashScreen = crashStore == null || crashStore.isCrashScreenEnabled();
                    // Guard against tight crash loops (< 1.5s apart).
                    if (allowCrashScreen && appContext != null && (now - prevCrashTs) > 1_500L) {
                        launchedCrashScreen = launchCrashScreen(excClass, excMsg, trace, json, isLaunchCrash, extractTopLocation(e));
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (launchedCrashScreen) {
                        android.os.Process.killProcess(android.os.Process.myPid());
                        System.exit(10);
                    } else if (previous != null) {
                        previous.uncaughtException(t, e);
                    }
                }
            }
        });
    }

    private void installStdioTees() {
        System.setOut(new PrintStream(new LineForwardingStream(System.out, 'I', TAG_SYSTEM_OUT), true));
        System.setErr(new PrintStream(new LineForwardingStream(System.err, 'W', TAG_SYSTEM_ERR), true));
    }

    private void startLogcatReader() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() { runLogcat(); }
        }, "ide-applog-logcat");
        t.setDaemon(true);
        t.start();
    }

    private void runLogcat() {
        Process proc = null;
        try {
            // -v tag: "<priority>/<tag>: <message>". -T 1: show the most recent line then follow live (so we
            // start near "now" instead of dumping the whole circular buffer). Own-PID only (no READ_LOGS needed).
            proc = new ProcessBuilder("logcat", "-v", "tag", "-T", "1")
                .redirectErrorStream(true)
                .start();
            BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), UTF8));
            char lastLevel = 'I';
            String lastTag = "";
            String line;
            while ((line = reader.readLine()) != null) {
                char level = lastLevel;
                String tag = lastTag;
                String message = line;
                // Parse "P/tag: message"; a line that doesn't match is a continuation of the previous entry.
                if (line.length() > 2 && line.charAt(1) == '/') {
                    int colon = line.indexOf(':', 2);
                    if (colon > 2) {
                        level = line.charAt(0);
                        tag = line.substring(2, colon).trim();
                        message = line.length() > colon + 2 ? line.substring(colon + 2) : "";
                    }
                }
                lastLevel = level;
                lastTag = tag;
                // These are already forwarded by the stdio tees / the uncaught handler — don't duplicate them.
                if (SELF_TAG.equals(tag) || TAG_SYSTEM_OUT.equals(tag) || TAG_SYSTEM_ERR.equals(tag)
                    || TAG_ANDROID_RUNTIME.equals(tag)) continue;
                log(System.currentTimeMillis(), pid, level, tag, message);
            }
        } catch (Throwable blocked) {
            // exec denied (SELinux) or logcat unavailable — the stdio tees + crash handler still work. Surface a
            // one-off note so an otherwise-empty tab isn't read as a total failure: on this device android.util.Log
            // output can't be captured, but println/System.err and crashes are still forwarded. (Sent via log(),
            // not the parser, so the SELF_TAG duplicate-filter above doesn't drop it.)
            log(System.currentTimeMillis(), pid, 'W', SELF_TAG,
                "android.util.Log output can't be captured on this device (logcat access is blocked). "
                    + "System.out/System.err (println) and uncaught exceptions are still forwarded.");
        } finally {
            if (proc != null) try { proc.destroy(); } catch (Throwable ignored) {}
        }
    }

    /** Enqueue a LOG record (drop-oldest when the queue is full so we never block the app or OOM it). */
    private void log(long timestampMs, int tid, char level, String tag, String message) {
        IdeNetworkTap.observeLogLine(tag, message);
        recordBreadcrumb(level, tag, message);
        String safeTag = tag == null ? "" : tag.replace('\t', ' ');
        String payload = "L\t" + timestampMs + "\t" + pid + "\t" + tid + "\t" + level + "\t" + safeTag + "\t"
            + (message == null ? "" : message);
        enqueueFrame(payload);
    }

    private void enqueueFrame(String payload) {
        if (!queue.offer(payload)) {
            queue.poll();
            queue.offer(payload);
        }
    }

    private void recordBreadcrumb(char level, String tag, String message) {
        if (TAG_ANDROID_RUNTIME.equals(tag)) return;
        String entry = level + "/" + (tag == null ? "" : tag) + ": " + truncate(message == null ? "" : message.replace('\n', ' '), MAX_BREADCRUMB_CHARS);
        synchronized (breadcrumbLock) {
            breadcrumbs[breadcrumbCursor] = entry;
            breadcrumbCursor = (breadcrumbCursor + 1) % MAX_BREADCRUMBS;
            if (breadcrumbCount < MAX_BREADCRUMBS) breadcrumbCount++;
        }
    }

    private List<String> snapshotBreadcrumbs() {
        List<String> out = new ArrayList<String>(MAX_BREADCRUMBS);
        synchronized (breadcrumbLock) {
            int start = (breadcrumbCursor - breadcrumbCount + MAX_BREADCRUMBS) % MAX_BREADCRUMBS;
            for (int i = 0; i < breadcrumbCount; i++) {
                String line = breadcrumbs[(start + i) % MAX_BREADCRUMBS];
                if (line != null) out.add(line);
            }
        }
        return out;
    }

    private IdeErrorGrouper.Callback newGroupedErrorCallback() {
        return new IdeErrorGrouper.Callback() {
            @Override public void onErrorGrouped(String exceptionClass, String message, String stackTrace, long timestampMs) {
                try {
                    String id = timestampMs + "_" + pid + "_nf" + crashSeq.incrementAndGet();
                    String json = buildCrashJson(
                        id,
                        "NON_FATAL",
                        timestampMs,
                        pid,
                        Thread.currentThread().getName(),
                        false,
                        inspectorAgent != null ? inspectorAgent.getResumedActivityName() : "",
                        exceptionClass,
                        truncate(message, MAX_MESSAGE_CHARS),
                        truncate(stackTrace, MAX_STACK_TRACE_CHARS),
                        snapshotBreadcrumbs(),
                        false
                    );
                    enqueueFrame("C\t" + json);
                } catch (Throwable ignored) {
                }
            }
        };
    }

    private void startHistoricalExitCollector() {
        if (Build.VERSION.SDK_INT < 30 || appContext == null || crashStore == null) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { collectHistoricalExitReasons(); }
        }, "ide-applog-exitinfo");
        t.setDaemon(true);
        t.start();
    }

    private void collectHistoricalExitReasons() {
        try {
            Object svc = appContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (!(svc instanceof ActivityManager)) return;
            Method getReasons = svc.getClass().getMethod("getHistoricalProcessExitReasons", String.class, int.class, int.class);
            Object rawList = getReasons.invoke(svc, packageName, Integer.valueOf(0), Integer.valueOf(10));
            if (!(rawList instanceof List)) return;
            List<?> list = (List<?>) rawList;
            if (list.isEmpty()) return;

            long watermark = crashStore.readLastExitWatermark();
            long maxSeen = watermark;
            long lastJavaCrashTs = crashStore.readLastJavaCrashTs();
            boolean savedAny = false;

            for (int i = 0; i < list.size(); i++) {
                Object info = list.get(i);
                if (info == null) continue;
                long ts = invokeLong(info, "getTimestamp", 0L);
                if (ts <= watermark) continue;
                if (ts > maxSeen) maxSeen = ts;

                int reason = invokeInt(info, "getReason", -1);
                String kind;
                String defaultTitle;
                if (reason == EXIT_REASON_ANR) {
                    kind = "ANR";
                    defaultTitle = "Application Not Responding (ANR)";
                } else if (reason == EXIT_REASON_CRASH_NATIVE) {
                    kind = "NATIVE";
                    defaultTitle = "Native Crash (SIGSEGV/Signal)";
                } else if (reason == EXIT_REASON_INIT_FAILURE) {
                    kind = "LAUNCH_CRASH";
                    defaultTitle = "App Initialization Failure";
                } else if (reason == EXIT_REASON_LOW_MEMORY) {
                    kind = "OOM";
                    defaultTitle = "Out of Memory / LMK Kill";
                } else if (reason == EXIT_REASON_CRASH) {
                    // Skip if our Java uncaught-exception handler already recorded this crash.
                    if (lastJavaCrashTs > 0L && Math.abs(ts - lastJavaCrashTs) <= 5_000L) continue;
                    kind = "CRASH";
                    defaultTitle = "Process Crash (ExitInfo)";
                } else {
                    continue;
                }

                int exitPid = invokeInt(info, "getPid", 0);
                String desc = invokeString(info, "getDescription", "");
                String procName = invokeString(info, "getProcessName", packageName);
                String traceText = desc != null ? desc : "";
                if (reason == EXIT_REASON_ANR) {
                    String anrTrace = readExitTraceStream(info);
                    if (anrTrace.length() > 0) {
                        traceText = (traceText.length() > 0 ? traceText + "\n\n" : "") + anrTrace;
                    }
                }
                if (traceText.length() == 0) {
                    traceText = defaultTitle + " (process=" + procName + ", pid=" + exitPid + ")";
                }

                String id = ts + "_" + exitPid + "_exit" + reason;
                String json = buildCrashJson(
                    id,
                    kind,
                    ts,
                    exitPid,
                    procName != null ? procName : "",
                    reason == EXIT_REASON_INIT_FAILURE,
                    "",
                    defaultTitle,
                    truncate(desc != null ? desc : "", MAX_MESSAGE_CHARS),
                    truncate(traceText, MAX_STACK_TRACE_CHARS),
                    new ArrayList<String>(),
                    true
                );
                crashStore.save(id, json);
                savedAny = true;
            }

            if (maxSeen > watermark) {
                crashStore.writeLastExitWatermark(maxSeen);
            }
            if (savedAny) {
                IBinder b = sink;
                if (b != null) replayPendingCrashes(b);
            }
        } catch (Throwable ignored) {
        }
    }

    private String readExitTraceStream(Object exitInfo) {
        InputStream in = null;
        try {
            Method m = exitInfo.getClass().getMethod("getTraceInputStream");
            Object res = m.invoke(exitInfo);
            if (!(res instanceof InputStream)) return "";
            in = (InputStream) res;
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0 && bos.size() < MAX_ANR_TRACE_BYTES) {
                int remain = MAX_ANR_TRACE_BYTES - bos.size();
                bos.write(buf, 0, Math.min(n, remain));
            }
            return new String(bos.toByteArray(), UTF8);
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private void replayPendingCrashes(IBinder binder) {
        if (crashStore == null || binder == null) return;
        synchronized (replayLock) {
            List<IdeCrashStore.PendingCrash> pending = crashStore.listPending();
            for (int i = 0; i < pending.size(); i++) {
                IdeCrashStore.PendingCrash p = pending.get(i);
                if (submitCrashSync(binder, p.json)) {
                    crashStore.delete(p.id);
                } else {
                    break;
                }
            }
        }
    }

    private String buildCrashJson(
        String id,
        String kind,
        long timestampMs,
        int crashPid,
        String threadName,
        boolean isLaunchCrash,
        String activity,
        String exceptionClass,
        String message,
        String stackTrace,
        List<String> crumbs,
        boolean fromExitInfo
    ) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append('{');
        MiniJson.appendKv(sb, "id", id, false);
        MiniJson.appendKv(sb, "kind", kind, true);
        MiniJson.appendKvLong(sb, "timestampMs", timestampMs, true);
        MiniJson.appendKv(sb, "packageName", packageName, true);
        MiniJson.appendKvInt(sb, "pid", crashPid, true);
        MiniJson.appendKv(sb, "thread", threadName, true);
        MiniJson.appendKvBool(sb, "isLaunchCrash", isLaunchCrash, true);
        MiniJson.appendKv(sb, "activity", activity, true);
        MiniJson.appendKv(sb, "exceptionClass", exceptionClass, true);
        MiniJson.appendKv(sb, "message", message, true);
        MiniJson.appendKv(sb, "stackTrace", stackTrace, true);
        sb.append(",\"breadcrumbs\":[");
        for (int i = 0; i < crumbs.size(); i++) {
            if (i > 0) sb.append(',');
            MiniJson.appendString(sb, crumbs.get(i));
        }
        sb.append(']');
        MiniJson.appendKvInt(sb, "sdkInt", Build.VERSION.SDK_INT, true);
        String dev = (Build.MANUFACTURER == null ? "" : Build.MANUFACTURER) + " " + (Build.MODEL == null ? "" : Build.MODEL);
        MiniJson.appendKv(sb, "device", dev.trim(), true);
        MiniJson.appendKvBool(sb, "fromExitInfo", fromExitInfo, true);
        sb.append('}');
        return sb.toString();
    }

    private static String truncate(String s, int maxChars) {
        if (s == null) return "";
        if (s.length() <= maxChars) return s;
        return s.substring(0, maxChars) + "\n... (truncated)";
    }

    private static int invokeInt(Object target, String name, int fallback) {
        try {
            Object res = target.getClass().getMethod(name).invoke(target);
            return res instanceof Number ? ((Number) res).intValue() : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static long invokeLong(Object target, String name, long fallback) {
        try {
            Object res = target.getClass().getMethod(name).invoke(target);
            return res instanceof Number ? ((Number) res).longValue() : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String invokeString(Object target, String name, String fallback) {
        try {
            Object res = target.getClass().getMethod(name).invoke(target);
            return res instanceof String ? (String) res : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    // --- the single Binder writer ----------------------------------------------------------------

    private void runSender() {
        if (!bound) return; // IDE not installed / not visible / bind refused — give up quietly
        IBinder binder = awaitSink();
        if (binder == null) return;
        boolean helloSent = false;
        List<String> batch = new ArrayList<String>();
        while (true) {
            try {
                IBinder b = sink;
                if (b == null) {
                    // Binding dropped (the IDE stopped) — wait for it to come back, then resend HELLO.
                    b = awaitSink();
                    if (b == null) return;
                    helloSent = false;
                }
                if (!helloSent) {
                    submit(b, new String[]{ hello() });
                    registerInspectorAgent(b);
                    replayPendingCrashes(b);
                    helloSent = true;
                }
                long waitMs = (errorGrouper != null && errorGrouper.hasPending()) ? 1_500L : 30_000L;
                String first = queue.poll(waitMs, TimeUnit.MILLISECONDS);
                if (errorGrouper != null) {
                    errorGrouper.flushIfIdle(System.currentTimeMillis());
                }
                if (first == null) continue; // idle — keep the loop alive
                batch.clear();
                batch.add(first);
                queue.drainTo(batch, SUBMIT_BATCH_MAX - 1);
                submit(b, batch.toArray(new String[batch.size()]));
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                // The binding died mid-submit (DeadObjectException / RemoteException). Drop it and loop: the
                // outer awaitSink waits for the IDE to come back.
                sink = null;
            }
        }
    }

    /**
     * Block until the IDE's sink binder is available, or null when interrupted. No deadline: the binding is
     * delivered whenever the IDE is (or comes back) up, possibly long after this app started. This is a daemon
     * thread parked on a lock, and the queue drops its oldest records meanwhile, so waiting costs nothing.
     */
    private IBinder awaitSink() {
        synchronized (bindLock) {
            while (sink == null) {
                try {
                    bindLock.wait();
                } catch (InterruptedException e) {
                    return null;
                }
            }
            return sink;
        }
    }

    /** The one-time HELLO frame identifying this app to the IDE (which gates on the launched package). */
    private String hello() {
        return "H\t" + PROTOCOL_VERSION + "\t" + packageName + "\t" + pid + "\t" + token;
    }

    /** Register the App Inspector agent binder with the IDE; if enabled by IDE settings, activates network tap. */
    private void registerInspectorAgent(IBinder binder) {
        if (inspectorAgent == null) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(BINDER_DESCRIPTOR);
            data.writeString(packageName);
            data.writeInt(pid);
            data.writeStrongBinder(inspectorAgent);
            if (binder.transact(TXN_REGISTER_AGENT, data, reply, 0)) {
                reply.readException();
                boolean inspectorEnabled = reply.readInt() != 0;
                if (reply.dataAvail() >= 4 && crashStore != null) {
                    crashStore.writeCrashScreenEnabled(reply.readInt() != 0);
                }
                if (inspectorEnabled) {
                    IdeNetworkTap.install();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private boolean launchCrashScreen(
        String excClass,
        String excMsg,
        String trace,
        String crashJson,
        boolean isLaunchCrash,
        String topLocation
    ) {
        try {
            Intent intent = new Intent(appContext, IdeCrashActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            intent.putExtra(EXTRA_PACKAGE_NAME, packageName);
            intent.putExtra(EXTRA_CRASH_JSON, crashJson);
            intent.putExtra(IdeCrashActivity.EXTRA_EXCEPTION_CLASS, excClass);
            intent.putExtra(IdeCrashActivity.EXTRA_MESSAGE, excMsg);
            intent.putExtra(IdeCrashActivity.EXTRA_STACK_TRACE, trace);
            intent.putExtra(IdeCrashActivity.EXTRA_IS_LAUNCH, isLaunchCrash);
            intent.putExtra(IdeCrashActivity.EXTRA_TOP_LOCATION, topLocation);
            appContext.startActivity(intent);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String extractTopLocation(Throwable e) {
        if (e == null) return "";
        try {
            StackTraceElement[] frames = e.getStackTrace();
            if (frames == null) return "";
            String fallback = "";
            String stripped = packageName;
            int dbg = stripped.lastIndexOf(".debug");
            if (dbg > 0) stripped = stripped.substring(0, dbg);
            for (int i = 0; i < frames.length; i++) {
                StackTraceElement f = frames[i];
                if (f == null || f.getFileName() == null) continue;
                String cls = f.getClassName() != null ? f.getClassName() : "";
                String loc = f.getLineNumber() > 0 ? (f.getFileName() + ":" + f.getLineNumber()) : f.getFileName();
                if (fallback.length() == 0) fallback = loc;
                if (stripped.length() > 0 && cls.startsWith(stripped + ".")) {
                    return loc;
                }
            }
            return fallback;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Submit a crash JSON synchronously so the IDE persists it before the crashing process exits. */
    private boolean submitCrashSync(IBinder binder, String jsonPayload) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(BINDER_DESCRIPTOR);
            data.writeString(packageName);
            data.writeString(jsonPayload);
            if (binder.transact(TXN_SUBMIT_CRASH, data, reply, 0)) {
                reply.readException();
                return reply.readInt() != 0;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** Submit a batch of wire-payload frames to the IDE over Binder (oneway — never blocks the app). */
    private void submit(IBinder binder, String[] frames) throws Exception {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(BINDER_DESCRIPTOR);
            data.writeStringArray(frames);
            binder.transact(TXN_SUBMIT, data, null, IBinder.FLAG_ONEWAY);
        } finally {
            data.recycle();
        }
    }

    /**
     * An {@link OutputStream} that writes through to the original stream (so normal logging is unaffected) and
     * forwards each completed line to the bridge as a LOG record.
     */
    private final class LineForwardingStream extends OutputStream {
        private final OutputStream delegate;
        private final char level;
        private final String tag;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream(128);

        LineForwardingStream(OutputStream delegate, char level, String tag) {
            this.delegate = delegate;
            this.level = level;
            this.tag = tag;
        }

        @Override public void write(int b) throws java.io.IOException {
            delegate.write(b);
            if (b == '\n') {
                flushLine();
            } else if (b != '\r') {
                line.write(b);
            }
        }

        @Override public void flush() throws java.io.IOException {
            delegate.flush();
        }

        private void flushLine() {
            if (line.size() == 0) return;
            String text = new String(line.toByteArray(), UTF8);
            line.reset();
            long now = System.currentTimeMillis();
            if (TAG_SYSTEM_ERR.equals(tag) && errorGrouper != null) {
                errorGrouper.feedLine(text, now);
            }
            log(now, pid, level, tag, text);
        }
    }
}
