package dev.ide.android.shizuku;

import android.os.ParcelFileDescriptor;

/**
 * Privileged Shizuku UserService interface (runs under Shizuku's adb/root uid) for ADB-less silent APK
 * installs (via Binder ParcelFileDescriptor), instrumented tests, package quick-tools, and shell commands.
 */
interface IShizukuShellService {
    // Shizuku's UserService destroy transaction code is 16777115 (FIRST_CALL_TRANSACTION + 16777114).
    void destroy() = 16777114;

    int execCommand(String command) = 1;
    String execCapture(String command) = 2;
    String installApkFd(in ParcelFileDescriptor pfd, long sizeBytes) = 3;
}
