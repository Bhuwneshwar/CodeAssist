package dev.ide.applog;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Binder;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * In-process Binder agent hosted inside debuggable user builds.
 * Responds to App Inspector RPCs (Process/Threads overview, SQLite DB browser/query, SharedPreferences viewer/editor,
 * Live View hierarchy dump, and Network traffic log) over an established Binder connection.
 */
final class IdeInspectorAgent extends Binder {

    static final String DESCRIPTOR = "dev.ide.applog.IAppInspector";

    static final int CMD_GET_OVERVIEW = 1;
    static final int CMD_LIST_DATABASES = 2;
    static final int CMD_QUERY_DATABASE = 3;
    static final int CMD_LIST_SHARED_PREFS = 4;
    static final int CMD_EDIT_SHARED_PREF = 5;
    static final int CMD_DUMP_LAYOUT = 6;
    static final int CMD_GET_NETWORK_LOG = 7;
    static final int CMD_CLEAR_NETWORK_LOG = 8;
    static final int CMD_GET_PROFILER_SAMPLE = 9;
    static final int CMD_FORCE_GC = 10;
    static final int CMD_SOFT_DEBUG_SET_BREAKPOINTS = 11;
    static final int CMD_SOFT_DEBUG_GET_STATE = 12;
    static final int CMD_SOFT_DEBUG_RESUME = 13;

    private static final int MAX_SQL_ROWS = 150;
    private static final int MAX_LAYOUT_NODES = 500;
    private static final int MAX_LAYOUT_DEPTH = 26;
    private static final int FRAME_RING_CAP = 120;

    private final Context appContext;
    private final String packageName;
    private final int pid;
    private volatile WeakReference<Activity> resumedActivity = new WeakReference<Activity>(null);

    // CPU sampling delta state
    private long lastCpuTimeMs = -1L;
    private long lastWallTimeMs = -1L;

    // Choreographer frame timing ring buffer (guarded by frameLock)
    private final Object frameLock = new Object();
    private final long[] frameDurationsNs = new long[FRAME_RING_CAP];
    private int frameCursor = 0;
    private int frameCountTotal = 0;
    private int jankyFramesTotal = 0;
    private long lastFrameVsyncNs = 0L;
    private long frameWindowStartMs = 0L;
    private int frameWindowCount = 0;
    private volatile boolean choreographerStarted = false;
    private volatile boolean choreographerFailed = false;

    IdeInspectorAgent(Context appContext, String packageName, int pid) {
        this.appContext = appContext;
        this.packageName = packageName;
        this.pid = pid;
    }

    void setResumedActivity(Activity activity) {
        this.resumedActivity = new WeakReference<Activity>(activity);
    }

    void clearResumedActivity(Activity activity) {
        Activity cur = this.resumedActivity.get();
        if (cur == activity) this.resumedActivity = new WeakReference<Activity>(null);
    }

    String getResumedActivityName() {
        Activity act = this.resumedActivity.get();
        return act != null ? act.getClass().getName() : "";
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        if (code >= CMD_GET_OVERVIEW && code <= CMD_SOFT_DEBUG_RESUME) {
            data.enforceInterface(DESCRIPTOR);
            String arg = data.readString();
            String jsonResult;
            try {
                switch (code) {
                    case CMD_GET_OVERVIEW: jsonResult = handleOverview(); break;
                    case CMD_LIST_DATABASES: jsonResult = handleListDatabases(); break;
                    case CMD_QUERY_DATABASE: jsonResult = handleQueryDatabase(arg); break;
                    case CMD_LIST_SHARED_PREFS: jsonResult = handleListSharedPrefs(); break;
                    case CMD_EDIT_SHARED_PREF: jsonResult = handleEditSharedPref(arg); break;
                    case CMD_DUMP_LAYOUT: jsonResult = handleDumpLayout(); break;
                    case CMD_GET_NETWORK_LOG: jsonResult = IdeNetworkTap.toJson(); break;
                    case CMD_CLEAR_NETWORK_LOG:
                        IdeNetworkTap.clear();
                        jsonResult = "{\"ok\":true}";
                        break;
                    case CMD_GET_PROFILER_SAMPLE:
                        ensureChoreographerStarted();
                        jsonResult = handleProfilerSample();
                        break;
                    case CMD_FORCE_GC:
                        System.gc();
                        Runtime.getRuntime().runFinalization();
                        System.gc();
                        jsonResult = handleProfilerSample();
                        break;
                    case CMD_SOFT_DEBUG_SET_BREAKPOINTS:
                        jsonResult = IdeSoftDebug.setBreakpointsJson(arg);
                        break;
                    case CMD_SOFT_DEBUG_GET_STATE:
                        jsonResult = IdeSoftDebug.getStateJson();
                        break;
                    case CMD_SOFT_DEBUG_RESUME:
                        jsonResult = IdeSoftDebug.resumeJson(arg);
                        break;
                    default: jsonResult = "{\"error\":\"Unknown inspector command\"}";
                }
            } catch (Throwable t) {
                jsonResult = "{\"error\":" + jsonString(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()) + "}";
            }
            if (reply != null) {
                reply.writeNoException();
                reply.writeString(jsonResult);
            }
            return true;
        }
        try {
            return super.onTransact(code, data, reply, flags);
        } catch (android.os.RemoteException e) {
            return false;
        }
    }

    private String handleOverview() {
        Runtime rt = Runtime.getRuntime();
        int usedMb = (int) ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L));
        int maxMb = (int) (rt.maxMemory() / (1024L * 1024L));
        Activity act = resumedActivity.get();
        String actName = act != null ? act.getClass().getName() : "";

        Map<Thread, StackTraceElement[]> allThreads = Thread.getAllStackTraces();
        List<Thread> sorted = new ArrayList<Thread>(allThreads.keySet());
        Collections.sort(sorted, new Comparator<Thread>() {
            @Override public int compare(Thread a, Thread b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });

        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        MiniJson.appendKv(sb, "packageName", packageName, false);
        MiniJson.appendKvInt(sb, "pid", pid, true);
        MiniJson.appendKv(sb, "activityName", actName, true);
        MiniJson.appendKvInt(sb, "heapUsedMb", usedMb, true);
        MiniJson.appendKvInt(sb, "heapMaxMb", maxMb, true);
        sb.append(",\"threads\":[");
        int count = Math.min(sorted.size(), 60);
        for (int i = 0; i < count; i++) {
            Thread t = sorted.get(i);
            StackTraceElement[] st = allThreads.get(t);
            String top = (st != null && st.length > 0) ? (" — " + st[0].getClassName() + "." + st[0].getMethodName() + ":" + st[0].getLineNumber()) : "";
            if (i > 0) sb.append(',');
            MiniJson.appendString(sb, t.getName() + " [" + t.getState().name() + "]" + top);
        }
        sb.append("]}");
        return sb.toString();
    }

    private String handleListDatabases() {
        String[] dbNames = appContext.databaseList();
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"databases\":[");
        boolean firstDb = true;
        if (dbNames != null) {
            for (String name : dbNames) {
                if (name == null || name.endsWith("-journal") || name.endsWith("-wal") || name.endsWith("-shm")) continue;
                File file = appContext.getDatabasePath(name);
                if (!file.exists() || !file.isFile()) continue;
                if (!firstDb) sb.append(',');
                firstDb = false;
                sb.append('{');
                MiniJson.appendKv(sb, "name", name, false);
                MiniJson.appendKvLong(sb, "sizeBytes", file.length(), true);
                sb.append(",\"tables\":[");
                SQLiteDatabase db = null;
                Cursor c = null;
                try {
                    db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
                    c = db.rawQuery(
                        "SELECT name, COALESCE(sql, '') FROM sqlite_master WHERE type IN ('table','view') AND name NOT LIKE 'sqlite_%' ORDER BY name",
                        null
                    );
                    boolean firstTbl = true;
                    while (c.moveToNext()) {
                        String tbl = c.getString(0);
                        String sql = c.getString(1);
                        int rowCnt = queryRowCount(db, tbl);
                        if (!firstTbl) sb.append(',');
                        firstTbl = false;
                        sb.append('{');
                        MiniJson.appendKv(sb, "name", tbl, false);
                        MiniJson.appendKvInt(sb, "rowCount", rowCnt, true);
                        MiniJson.appendKv(sb, "sql", sql != null ? sql : "", true);
                        sb.append('}');
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) try { c.close(); } catch (Throwable ignored) {}
                    if (db != null) try { db.close(); } catch (Throwable ignored) {}
                }
                sb.append("]}");
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    private static int queryRowCount(SQLiteDatabase db, String table) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT COUNT(*) FROM \"" + table.replace("\"", "\"\"") + "\"", null);
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Throwable t) {
            return -1;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private String handleQueryDatabase(String argJson) {
        Map<String, String> args = MiniJson.parseFlatObject(argJson);
        String dbName = args.get("dbName");
        String sql = args.get("sql");
        if (dbName == null || sql == null || sql.trim().isEmpty()) {
            return "{\"error\":\"Missing dbName or sql\"}";
        }
        File file = appContext.getDatabasePath(dbName);
        if (!file.exists()) return "{\"error\":\"Database not found: " + dbName + "\"}";

        long t0 = System.currentTimeMillis();
        String trimmed = sql.trim();
        String upper = trimmed.toUpperCase();
        boolean isQuery = upper.startsWith("SELECT") || upper.startsWith("PRAGMA") || upper.startsWith("WITH") || upper.startsWith("EXPLAIN");

        SQLiteDatabase db = null;
        Cursor cursor = null;
        try {
            db = SQLiteDatabase.openDatabase(
                file.getAbsolutePath(),
                null,
                isQuery ? SQLiteDatabase.OPEN_READONLY : SQLiteDatabase.OPEN_READWRITE
            );
            StringBuilder sb = new StringBuilder(1024);
            sb.append('{');
            if (isQuery) {
                cursor = db.rawQuery(trimmed, null);
                String[] cols = cursor.getColumnNames();
                sb.append("\"columns\":[");
                for (int i = 0; i < cols.length; i++) {
                    if (i > 0) sb.append(',');
                    MiniJson.appendString(sb, cols[i]);
                }
                sb.append("],\"rows\":[");
                int rowCount = 0;
                while (cursor.moveToNext() && rowCount < MAX_SQL_ROWS) {
                    if (rowCount > 0) sb.append(',');
                    sb.append('[');
                    for (int c = 0; c < cols.length; c++) {
                        if (c > 0) sb.append(',');
                        MiniJson.appendString(sb, readCell(cursor, c));
                    }
                    sb.append(']');
                    rowCount++;
                }
                sb.append("]");
                MiniJson.appendKvInt(sb, "rowCount", rowCount, true);
                MiniJson.appendKvLong(sb, "durationMs", Math.max(1L, System.currentTimeMillis() - t0), true);
                if (cursor.getCount() > MAX_SQL_ROWS) {
                    MiniJson.appendKv(sb, "message", "Showing first " + MAX_SQL_ROWS + " of " + cursor.getCount() + " rows", true);
                }
            } else {
                db.execSQL(trimmed);
                sb.append("\"columns\":[],\"rows\":[]");
                MiniJson.appendKvInt(sb, "rowCount", 0, true);
                MiniJson.appendKvLong(sb, "durationMs", Math.max(1L, System.currentTimeMillis() - t0), true);
                MiniJson.appendKv(sb, "message", "Statement executed successfully", true);
            }
            sb.append('}');
            return sb.toString();
        } catch (Throwable t) {
            return "{\"error\":" + jsonString(t.getMessage() != null ? t.getMessage() : "SQL failed")
                + ",\"durationMs\":" + Math.max(1L, System.currentTimeMillis() - t0) + "}";
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readCell(Cursor cursor, int col) {
        try {
            int type = cursor.getType(col);
            switch (type) {
                case Cursor.FIELD_TYPE_NULL: return "NULL";
                case Cursor.FIELD_TYPE_INTEGER: return Long.toString(cursor.getLong(col));
                case Cursor.FIELD_TYPE_FLOAT: return Double.toString(cursor.getDouble(col));
                case Cursor.FIELD_TYPE_BLOB:
                    byte[] blob = cursor.getBlob(col);
                    return "<BLOB " + (blob != null ? blob.length : 0) + "B>";
                default:
                    String s = cursor.getString(col);
                    return s == null ? "NULL" : (s.length() > 300 ? s.substring(0, 300) + "…" : s);
            }
        } catch (Throwable t) {
            return "?";
        }
    }

    private String handleListSharedPrefs() {
        File dataDir = new File(appContext.getApplicationInfo().dataDir);
        File prefsDir = new File(dataDir, "shared_prefs");
        File[] files = prefsDir.exists() ? prefsDir.listFiles() : null;
        List<String> names = new ArrayList<String>();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".xml")) {
                    String n = f.getName();
                    names.add(n.substring(0, n.length() - 4));
                }
            }
        }
        Collections.sort(names);

        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"files\":[");
        for (int i = 0; i < names.size(); i++) {
            String prefName = names.get(i);
            if (i > 0) sb.append(',');
            sb.append('{');
            MiniJson.appendKv(sb, "name", prefName, false);
            sb.append(",\"entries\":[");
            SharedPreferences sp = appContext.getSharedPreferences(prefName, Context.MODE_PRIVATE);
            Map<String, ?> all = sp.getAll();
            List<String> keys = new ArrayList<String>(all.keySet());
            Collections.sort(keys);
            for (int k = 0; k < keys.size(); k++) {
                String key = keys.get(k);
                Object val = all.get(key);
                if (k > 0) sb.append(',');
                sb.append('{');
                MiniJson.appendKv(sb, "key", key, false);
                MiniJson.appendKv(sb, "type", prefType(val), true);
                MiniJson.appendKv(sb, "value", String.valueOf(val), true);
                sb.append('}');
            }
            sb.append("]}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String prefType(Object val) {
        if (val instanceof Boolean) return "BOOLEAN";
        if (val instanceof Integer) return "INT";
        if (val instanceof Long) return "LONG";
        if (val instanceof Float) return "FLOAT";
        if (val instanceof Set) return "STRING_SET";
        return "STRING";
    }

    private String handleEditSharedPref(String argJson) {
        Map<String, String> args = MiniJson.parseFlatObject(argJson);
        String file = args.get("file");
        String key = args.get("key");
        String type = args.get("type");
        String val = args.get("value");
        boolean remove = "true".equalsIgnoreCase(args.get("remove"));
        if (file == null || key == null || key.isEmpty()) return "{\"error\":\"Missing file or key\"}";
        SharedPreferences.Editor ed = appContext.getSharedPreferences(file, Context.MODE_PRIVATE).edit();
        if (remove) {
            ed.remove(key);
        } else if ("BOOLEAN".equals(type)) {
            ed.putBoolean(key, Boolean.parseBoolean(val));
        } else if ("INT".equals(type)) {
            ed.putInt(key, Integer.parseInt(val != null ? val.trim() : "0"));
        } else if ("LONG".equals(type)) {
            ed.putLong(key, Long.parseLong(val != null ? val.trim() : "0"));
        } else if ("FLOAT".equals(type)) {
            ed.putFloat(key, Float.parseFloat(val != null ? val.trim() : "0"));
        } else {
            ed.putString(key, val != null ? val : "");
        }
        boolean ok = ed.commit();
        return ok ? "{\"ok\":true}" : "{\"error\":\"commit() returned false\"}";
    }

    private String handleDumpLayout() {
        final Activity act = resumedActivity.get();
        if (act == null || act.isFinishing()) {
            return "{\"error\":\"No resumed Activity visible in target app\"}";
        }
        final String[] holder = new String[1];
        final CountDownLatch latch = new CountDownLatch(1);
        Runnable captureTask = new Runnable() {
            @Override public void run() {
                try {
                    View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
                    DisplayMetrics dm = new DisplayMetrics();
                    act.getWindowManager().getDefaultDisplay().getMetrics(dm);
                    int w = decor != null && decor.getWidth() > 0 ? decor.getWidth() : dm.widthPixels;
                    int h = decor != null && decor.getHeight() > 0 ? decor.getHeight() : dm.heightPixels;
                    StringBuilder sb = new StringBuilder(2048);
                    sb.append('{');
                    MiniJson.appendKv(sb, "activityName", act.getClass().getSimpleName(), false);
                    MiniJson.appendKvInt(sb, "screenWidth", w, true);
                    MiniJson.appendKvInt(sb, "screenHeight", h, true);
                    sb.append(",\"root\":");
                    if (decor != null) {
                        int[] nodeBudget = new int[]{MAX_LAYOUT_NODES};
                        appendViewNode(sb, decor, "0", 0, nodeBudget);
                    } else {
                        sb.append("null");
                    }
                    sb.append('}');
                    holder[0] = sb.toString();
                } catch (Throwable t) {
                    holder[0] = "{\"error\":" + jsonString(t.getMessage() != null ? t.getMessage() : "Layout capture failed") + "}";
                } finally {
                    latch.countDown();
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            captureTask.run();
        } else {
            new Handler(Looper.getMainLooper()).post(captureTask);
            try {
                if (!latch.await(2500, TimeUnit.MILLISECONDS)) {
                    return "{\"error\":\"Timed out capturing UI thread layout\"}";
                }
            } catch (InterruptedException e) {
                return "{\"error\":\"Interrupted capturing layout\"}";
            }
        }
        return holder[0] != null ? holder[0] : "{\"error\":\"Empty layout\"}";
    }

    private void appendViewNode(StringBuilder sb, View v, String nodeId, int depth, int[] budget) {
        budget[0]--;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        int l = loc[0];
        int t = loc[1];
        int r = l + v.getWidth();
        int b = t + v.getHeight();
        String vis;
        switch (v.getVisibility()) {
            case View.VISIBLE: vis = "VISIBLE"; break;
            case View.INVISIBLE: vis = "INVISIBLE"; break;
            default: vis = "GONE"; break;
        }
        String viewId = null;
        if (v.getId() != View.NO_ID) {
            try { viewId = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable ignored) {}
        }
        String text = null;
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && cs.length() > 0) {
                String raw = cs.toString();
                text = raw.length() > 160 ? raw.substring(0, 160) + "…" : raw;
            }
        }
        CharSequence descCs = v.getContentDescription();
        String desc = descCs != null ? descCs.toString() : null;

        sb.append('{');
        MiniJson.appendKv(sb, "id", nodeId, false);
        MiniJson.appendKv(sb, "cls", v.getClass().getSimpleName(), true);
        MiniJson.appendKvNullable(sb, "viewId", viewId, true);
        MiniJson.appendKvInt(sb, "l", l, true);
        MiniJson.appendKvInt(sb, "t", t, true);
        MiniJson.appendKvInt(sb, "r", r, true);
        MiniJson.appendKvInt(sb, "b", b, true);
        MiniJson.appendKv(sb, "vis", vis, true);
        MiniJson.appendKvNullable(sb, "text", text, true);
        MiniJson.appendKvNullable(sb, "desc", desc, true);
        MiniJson.appendKvBool(sb, "clickable", v.isClickable(), true);
        MiniJson.appendKvBool(sb, "enabled", v.isEnabled(), true);
        sb.append(",\"alpha\":").append(v.getAlpha());
        sb.append(",\"pad\":[").append(v.getPaddingLeft()).append(',').append(v.getPaddingTop())
            .append(',').append(v.getPaddingRight()).append(',').append(v.getPaddingBottom()).append(']');
        sb.append(",\"ch\":[");
        boolean firstChild = true;
        if (v instanceof ViewGroup && depth < MAX_LAYOUT_DEPTH && budget[0] > 0) {
            ViewGroup vg = (ViewGroup) v;
            int cnt = vg.getChildCount();
            for (int i = 0; i < cnt && budget[0] > 0; i++) {
                View child = vg.getChildAt(i);
                if (child == null) continue;
                if (!firstChild) sb.append(',');
                firstChild = false;
                appendViewNode(sb, child, nodeId + "." + i, depth + 1, budget);
            }
        }
        // Reflection-only Jetpack Compose Semantics tree walk (zero hard Compose dependencies).
        if (depth < MAX_LAYOUT_DEPTH && budget[0] > 0 && isComposeHostView(v)) {
            appendComposeRoot(sb, v, nodeId, l, t, depth + 1, budget, firstChild);
        }
        sb.append("]}");
    }

    private boolean isComposeHostView(View v) {
        String name = v.getClass().getName();
        return name.contains("AndroidComposeView") || findNoArgMethod(v.getClass(), "getSemanticsOwner") != null;
    }

    private void appendComposeRoot(
        StringBuilder sb,
        View hostView,
        String parentId,
        int offsetX,
        int offsetY,
        int depth,
        int[] budget,
        boolean firstChild
    ) {
        try {
            java.lang.reflect.Method ownerMethod = findNoArgMethod(hostView.getClass(), "getSemanticsOwner");
            if (ownerMethod == null) return;
            Object owner = ownerMethod.invoke(hostView);
            if (owner == null) return;
            java.lang.reflect.Method rootMethod = findNoArgMethod(owner.getClass(), "getUnmergedRootSemanticsNode");
            if (rootMethod == null) rootMethod = findNoArgMethod(owner.getClass(), "getRootSemanticsNode");
            if (rootMethod == null) return;
            Object root = rootMethod.invoke(owner);
            if (root == null) return;
            appendComposeNode(sb, root, parentId + ".c0", offsetX, offsetY, depth, budget, firstChild);
        } catch (Throwable ignored) {
            // Compose runtime version may differ; keep classic View tree intact.
        }
    }

    private boolean appendComposeNode(
        StringBuilder sb,
        Object node,
        String nodeId,
        int offsetX,
        int offsetY,
        int depth,
        int[] budget,
        boolean isFirstSibling
    ) {
        if (node == null || budget[0] <= 0 || depth > MAX_LAYOUT_DEPTH) return isFirstSibling;
        budget[0]--;
        int l = offsetX;
        int t = offsetY;
        int r = offsetX;
        int b = offsetY;
        try {
            java.lang.reflect.Method boundsMethod = findNoArgMethod(node.getClass(), "getBoundsInRoot");
            if (boundsMethod != null) {
                Object rect = boundsMethod.invoke(node);
                if (rect != null) {
                    l = offsetX + Math.round(invokeFloatGetter(rect, "getLeft"));
                    t = offsetY + Math.round(invokeFloatGetter(rect, "getTop"));
                    r = offsetX + Math.round(invokeFloatGetter(rect, "getRight"));
                    b = offsetY + Math.round(invokeFloatGetter(rect, "getBottom"));
                }
            }
        } catch (Throwable ignored) {}

        String roleLabel = null;
        String testTag = null;
        String text = null;
        String desc = null;
        boolean clickable = false;
        boolean enabled = true;
        StringBuilder semMeta = new StringBuilder();

        try {
            java.lang.reflect.Method cfgMethod = findNoArgMethod(node.getClass(), "getConfig");
            Object cfg = cfgMethod != null ? cfgMethod.invoke(node) : null;
            if (cfg instanceof Iterable) {
                for (Object item : (Iterable<?>) cfg) {
                    if (!(item instanceof Map.Entry)) continue;
                    Map.Entry<?, ?> entry = (Map.Entry<?, ?>) item;
                    Object k = entry.getKey();
                    Object val = entry.getValue();
                    String keyName = extractSemanticsKeyName(k);
                    if (keyName == null) continue;
                    if ("Role".equals(keyName) && val != null) {
                        roleLabel = val.toString();
                    } else if ("TestTag".equals(keyName) && val != null) {
                        testTag = val.toString();
                    } else if (("Text".equals(keyName) || "EditableText".equals(keyName)) && val != null && text == null) {
                        text = clipText(val.toString());
                    } else if ("ContentDescription".equals(keyName) && val != null && desc == null) {
                        desc = clipText(val.toString());
                    } else if ("OnClick".equals(keyName)) {
                        clickable = true;
                    } else if ("Disabled".equals(keyName)) {
                        enabled = false;
                    } else if ("Selected".equals(keyName) || "ToggleableState".equals(keyName) || "StateDescription".equals(keyName)) {
                        if (semMeta.length() > 0) semMeta.append(", ");
                        semMeta.append(keyName).append('=').append(val);
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (!isFirstSibling) sb.append(',');
        String cls = roleLabel != null && !roleLabel.isEmpty() ? "Compose:" + roleLabel : "Compose:Node";
        sb.append('{');
        MiniJson.appendKv(sb, "id", nodeId, false);
        MiniJson.appendKv(sb, "cls", cls, true);
        MiniJson.appendKvNullable(sb, "viewId", testTag, true);
        MiniJson.appendKvInt(sb, "l", l, true);
        MiniJson.appendKvInt(sb, "t", t, true);
        MiniJson.appendKvInt(sb, "r", r, true);
        MiniJson.appendKvInt(sb, "b", b, true);
        MiniJson.appendKv(sb, "vis", (r > l && b > t) ? "VISIBLE" : "INVISIBLE", true);
        MiniJson.appendKvNullable(sb, "text", text, true);
        MiniJson.appendKvNullable(sb, "desc", desc, true);
        MiniJson.appendKvBool(sb, "clickable", clickable, true);
        MiniJson.appendKvBool(sb, "enabled", enabled, true);
        MiniJson.appendKvBool(sb, "isCompose", true, true);
        if (semMeta.length() > 0) {
            MiniJson.appendKv(sb, "semantics", clipText(semMeta.toString()), true);
        }
        sb.append(",\"alpha\":1.0,\"pad\":[0,0,0,0],\"ch\":[");
        try {
            java.lang.reflect.Method chMethod = findNoArgMethod(node.getClass(), "getChildren");
            Object childrenObj = chMethod != null ? chMethod.invoke(node) : null;
            if (childrenObj instanceof java.util.List) {
                java.util.List<?> children = (java.util.List<?>) childrenObj;
                boolean first = true;
                for (int i = 0; i < children.size() && budget[0] > 0; i++) {
                    first = appendComposeNode(sb, children.get(i), nodeId + "." + i, offsetX, offsetY, depth + 1, budget, first);
                }
            }
        } catch (Throwable ignored) {}
        sb.append("]}");
        return false;
    }

    private java.lang.reflect.Method findNoArgMethod(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                java.lang.reflect.Method m = cur.getMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private float invokeFloatGetter(Object target, String name) throws Exception {
        java.lang.reflect.Method m = target.getClass().getMethod(name);
        Object res = m.invoke(target);
        return (res instanceof Number) ? ((Number) res).floatValue() : 0f;
    }

    private String extractSemanticsKeyName(Object key) {
        if (key == null) return null;
        try {
            java.lang.reflect.Method m = key.getClass().getMethod("getName");
            Object res = m.invoke(key);
            if (res != null) return res.toString();
        } catch (Throwable ignored) {}
        return key.toString();
    }

    private String clipText(String raw) {
        if (raw == null) return null;
        return raw.length() > 160 ? raw.substring(0, 160) + "…" : raw;
    }

    private void ensureChoreographerStarted() {
        if (choreographerStarted || choreographerFailed) return;
        choreographerStarted = true;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    final Class<?> choreoClass = Class.forName("android.view.Choreographer");
                    final Class<?> cbClass = Class.forName("android.view.Choreographer$FrameCallback");
                    final Method getInst = choreoClass.getMethod("getInstance");
                    final Object choreo = getInst.invoke(null);
                    final Method postCb = choreoClass.getMethod("postFrameCallback", cbClass);
                    final Object[] cbHolder = new Object[1];
                    cbHolder[0] = Proxy.newProxyInstance(
                        cbClass.getClassLoader(),
                        new Class<?>[] { cbClass },
                        new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                                if ("doFrame".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof Long) {
                                    long frameTimeNs = ((Long) args[0]).longValue();
                                    onDoFrame(frameTimeNs);
                                    try {
                                        postCb.invoke(choreo, cbHolder[0]);
                                    } catch (Throwable ignored) {}
                                }
                                return null;
                            }
                        }
                    );
                    postCb.invoke(choreo, cbHolder[0]);
                } catch (Throwable t) {
                    choreographerFailed = true;
                }
            }
        });
    }

    private void onDoFrame(long frameTimeNs) {
        long nowMs = SystemClock.uptimeMillis();
        synchronized (frameLock) {
            if (lastFrameVsyncNs != 0L && frameTimeNs > lastFrameVsyncNs) {
                long deltaNs = frameTimeNs - lastFrameVsyncNs;
                frameDurationsNs[frameCursor % FRAME_RING_CAP] = deltaNs;
                frameCursor++;
                frameCountTotal++;
                if (deltaNs > 17_000_000L) {
                    jankyFramesTotal++;
                }
            }
            lastFrameVsyncNs = frameTimeNs;
            if (frameWindowStartMs == 0L) {
                frameWindowStartMs = nowMs;
            }
            frameWindowCount++;
        }
    }

    private String handleProfilerSample() {
        long nowWall = SystemClock.elapsedRealtime();
        long nowCpu = Process.getElapsedCpuTime();
        float cpuPct = 0f;
        if (lastWallTimeMs > 0L && nowWall > lastWallTimeMs && lastCpuTimeMs >= 0L && nowCpu >= lastCpuTimeMs) {
            long dWall = nowWall - lastWallTimeMs;
            long dCpu = nowCpu - lastCpuTimeMs;
            int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
            cpuPct = Math.min(100f, (dCpu * 100f) / (float) (dWall * cores));
        }
        lastWallTimeMs = nowWall;
        lastCpuTimeMs = nowCpu;

        Runtime rt = Runtime.getRuntime();
        float javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024f * 1024f);
        float javaMaxMb = rt.maxMemory() / (1024f * 1024f);
        float nativeUsedMb = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f);
        float pssTotalMb = javaUsedMb + nativeUsedMb;
        try {
            Debug.MemoryInfo mi = new Debug.MemoryInfo();
            Debug.getMemoryInfo(mi);
            int pssKb = mi.getTotalPss();
            if (pssKb > 0) pssTotalMb = pssKb / 1024f;
        } catch (Throwable ignored) {}

        float fps = 0f;
        int totalFrames;
        int jankyFrames;
        float p95Ms = 0f;
        long nowUptime = SystemClock.uptimeMillis();
        synchronized (frameLock) {
            totalFrames = frameCountTotal;
            jankyFrames = jankyFramesTotal;
            if (frameWindowStartMs > 0L && nowUptime > frameWindowStartMs && frameWindowCount > 0) {
                long elapsed = nowUptime - frameWindowStartMs;
                if (elapsed >= 250L) {
                    fps = Math.min(120f, (frameWindowCount * 1000f) / (float) elapsed);
                    frameWindowStartMs = nowUptime;
                    frameWindowCount = 0;
                }
            }
            int len = Math.min(frameCursor, FRAME_RING_CAP);
            if (len > 0) {
                long[] copy = new long[len];
                System.arraycopy(frameDurationsNs, 0, copy, 0, len);
                java.util.Arrays.sort(copy);
                int idx = Math.min(len - 1, (int) Math.floor(len * 0.95));
                p95Ms = copy[idx] / 1_000_000f;
                if (fps <= 0f && copy[len / 2] > 0L) {
                    fps = Math.min(120f, 1_000_000_000f / (float) copy[len / 2]);
                }
            }
        }

        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        List<Thread> sorted = new ArrayList<Thread>(all.keySet());
        Collections.sort(sorted, new Comparator<Thread>() {
            @Override public int compare(Thread a, Thread b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });

        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        MiniJson.appendKvLong(sb, "ts", System.currentTimeMillis(), false);
        sb.append(",\"fps\":").append(round1(fps));
        MiniJson.appendKvInt(sb, "totalFrames", totalFrames, true);
        MiniJson.appendKvInt(sb, "jankyFrames", jankyFrames, true);
        sb.append(",\"p95FrameMs\":").append(round1(p95Ms));
        sb.append(",\"javaUsedMb\":").append(round1(javaUsedMb));
        sb.append(",\"javaMaxMb\":").append(round1(javaMaxMb));
        sb.append(",\"nativeUsedMb\":").append(round1(nativeUsedMb));
        sb.append(",\"pssTotalMb\":").append(round1(pssTotalMb));
        sb.append(",\"cpuPct\":").append(round1(cpuPct));
        MiniJson.appendKvInt(sb, "threadCount", sorted.size(), true);
        sb.append(",\"threads\":[");
        int cap = Math.min(sorted.size(), 16);
        for (int i = 0; i < cap; i++) {
            Thread t = sorted.get(i);
            if (i > 0) sb.append(',');
            sb.append('{');
            MiniJson.appendKv(sb, "name", t.getName(), false);
            MiniJson.appendKv(sb, "state", t.getState().name(), true);
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static float round1(float v) {
        return Math.round(v * 10f) / 10f;
    }

    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder();
        MiniJson.appendString(sb, s);
        return sb.toString();
    }
}
