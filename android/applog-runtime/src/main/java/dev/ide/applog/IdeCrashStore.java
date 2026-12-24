package dev.ide.applog;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * On-disk pending crash / ANR / exit-info queue stored inside the debug app's private storage
 * ({@code noBackupFilesDir/ide_crashes/}, falling back to {@code filesDir/ide_crashes/}).
 *
 * <p>Guarantees zero-ADB crash capture even when the app crashes during startup before Binder binds, or while
 * the IDE is closed or killed by Android. Pure Java 8 (compatible with Android 4.1 stub jar via reflection).
 */
final class IdeCrashStore {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String DIR_NAME = "ide_crashes";
    private static final String PREFS_NAME = "dev.ide.applog.state";
    private static final String KEY_EXIT_WATERMARK = "last_exit_ts";
    private static final String KEY_JAVA_CRASH_TS = "last_java_crash_ts";
    private static final String KEY_CRASH_SCREEN_ENABLED = "crash_screen_enabled";
    private static final int MAX_PENDING_FILES = 20;
    private static final int MAX_FILE_BYTES = 96 * 1024;

    private final Context context;
    private final File dir;

    static final class PendingCrash {
        final String id;
        final String json;

        PendingCrash(String id, String json) {
            this.id = id;
            this.json = json;
        }
    }

    IdeCrashStore(Context context) {
        this.context = context;
        this.dir = resolveCrashDir(context);
    }

    private static File resolveCrashDir(Context context) {
        if (context == null) return null;
        File base = null;
        try {
            // getNoBackupFilesDir() was added in API 21; invoke via reflection for stub-jar compatibility.
            Method m = context.getClass().getMethod("getNoBackupFilesDir");
            Object res = m.invoke(context);
            if (res instanceof File) base = (File) res;
        } catch (Throwable ignored) {
        }
        if (base == null) {
            try {
                base = context.getFilesDir();
            } catch (Throwable ignored) {
            }
        }
        if (base == null) return null;
        return new File(base, DIR_NAME);
    }

    synchronized void save(String crashId, String jsonPayload) {
        if (dir == null || crashId == null || jsonPayload == null) return;
        try {
            if (!dir.exists() && !dir.mkdirs()) return;
            String safeId = sanitizeId(crashId);
            byte[] bytes = jsonPayload.getBytes(UTF8);
            if (bytes.length > MAX_FILE_BYTES) return;
            File target = new File(dir, safeId + ".json");
            File tmp = new File(dir, safeId + ".json.tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(bytes);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {
                }
            } finally {
                try { fos.close(); } catch (Throwable ignored) {}
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream direct = new FileOutputStream(target);
                try {
                    direct.write(bytes);
                    direct.flush();
                } finally {
                    try { direct.close(); } catch (Throwable ignored) {}
                }
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
            pruneOldFiles();
        } catch (Throwable ignored) {
        }
    }

    synchronized List<PendingCrash> listPending() {
        List<PendingCrash> out = new ArrayList<PendingCrash>();
        if (dir == null || !dir.isDirectory()) return out;
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) return out;
            List<File> jsonFiles = new ArrayList<File>();
            for (int i = 0; i < files.length; i++) {
                File f = files[i];
                if (f != null && f.isFile() && f.getName().endsWith(".json")) {
                    jsonFiles.add(f);
                }
            }
            Collections.sort(jsonFiles, new Comparator<File>() {
                @Override public int compare(File a, File b) {
                    long da = a.lastModified();
                    long db = b.lastModified();
                    if (da != db) return da < db ? -1 : 1;
                    return a.getName().compareTo(b.getName());
                }
            });
            for (int i = 0; i < jsonFiles.size(); i++) {
                File f = jsonFiles.get(i);
                String name = f.getName();
                String id = name.substring(0, name.length() - 5);
                String content = readFileUtf8(f);
                if (content != null && content.length() > 0) {
                    out.add(new PendingCrash(id, content));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    synchronized void delete(String crashId) {
        if (dir == null || crashId == null) return;
        try {
            File f = new File(dir, sanitizeId(crashId) + ".json");
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }

    long readLastExitWatermark() {
        SharedPreferences sp = prefs();
        if (sp == null) return 0L;
        try {
            return sp.getLong(KEY_EXIT_WATERMARK, 0L);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    void writeLastExitWatermark(long timestampMs) {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        try {
            sp.edit().putLong(KEY_EXIT_WATERMARK, timestampMs).apply();
        } catch (Throwable ignored) {
        }
    }

    long readLastJavaCrashTs() {
        SharedPreferences sp = prefs();
        if (sp == null) return 0L;
        try {
            return sp.getLong(KEY_JAVA_CRASH_TS, 0L);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    void writeLastJavaCrashTsSync(long timestampMs) {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        try {
            // commit() so the timestamp survives immediate process death right after uncaughtException.
            sp.edit().putLong(KEY_JAVA_CRASH_TS, timestampMs).commit();
        } catch (Throwable ignored) {
        }
    }

    boolean isCrashScreenEnabled() {
        SharedPreferences sp = prefs();
        if (sp == null) return true;
        try {
            return sp.getBoolean(KEY_CRASH_SCREEN_ENABLED, true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    void writeCrashScreenEnabled(boolean enabled) {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        try {
            sp.edit().putBoolean(KEY_CRASH_SCREEN_ENABLED, enabled).apply();
        } catch (Throwable ignored) {
        }
    }

    private SharedPreferences prefs() {
        if (context == null) return null;
        try {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void pruneOldFiles() {
        File[] files = dir.listFiles();
        if (files == null || files.length <= MAX_PENDING_FILES) return;
        List<File> jsonFiles = new ArrayList<File>();
        for (int i = 0; i < files.length; i++) {
            File f = files[i];
            if (f != null && f.isFile() && f.getName().endsWith(".json")) {
                jsonFiles.add(f);
            }
        }
        if (jsonFiles.size() <= MAX_PENDING_FILES) return;
        Collections.sort(jsonFiles, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                long da = a.lastModified();
                long db = b.lastModified();
                if (da != db) return da < db ? -1 : 1;
                return a.getName().compareTo(b.getName());
            }
        });
        int removeCount = jsonFiles.size() - MAX_PENDING_FILES;
        for (int i = 0; i < removeCount; i++) {
            try { jsonFiles.get(i).delete(); } catch (Throwable ignored) {}
        }
    }

    private static String readFileUtf8(File f) {
        FileInputStream fis = null;
        try {
            if (f.length() > MAX_FILE_BYTES) return null;
            fis = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(Math.max(f.length(), 64), MAX_FILE_BYTES));
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) >= 0) {
                bos.write(buf, 0, n);
                if (bos.size() > MAX_FILE_BYTES) return null;
            }
            return new String(bos.toByteArray(), UTF8);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (fis != null) try { fis.close(); } catch (Throwable ignored) {}
        }
    }

    private static String sanitizeId(String id) {
        StringBuilder sb = new StringBuilder(id.length());
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.length() == 0 ? "crash" : sb.toString();
    }
}
