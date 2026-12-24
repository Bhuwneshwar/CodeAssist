#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pty.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <unistd.h>

static char **copy_string_array(JNIEnv *env, jobjectArray array) {
    if (array == NULL) return NULL;
    jsize len = (*env)->GetArrayLength(env, array);
    char **out = (char **) calloc((size_t) len + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring item = (jstring) (*env)->GetObjectArrayElement(env, array, i);
        if (item == NULL) {
            out[i] = strdup("");
            continue;
        }
        const char *utf = (*env)->GetStringUTFChars(env, item, NULL);
        out[i] = utf ? strdup(utf) : strdup("");
        if (utf) (*env)->ReleaseStringUTFChars(env, item, utf);
        (*env)->DeleteLocalRef(env, item);
    }
    out[len] = NULL;
    return out;
}

static void free_string_array(char **arr) {
    if (!arr) return;
    for (int i = 0; arr[i] != NULL; i++) {
        free(arr[i]);
    }
    free(arr);
}

JNIEXPORT jintArray JNICALL
Java_dev_ide_android_terminal_NativePty_nativeOpenPty(
    JNIEnv *env,
    jclass clazz,
    jstring jCmd,
    jobjectArray jArgs,
    jobjectArray jEnv,
    jstring jWorkDir,
    jint rows,
    jint cols
) {
    (void) clazz;
    if (jCmd == NULL) return NULL;

    const char *cmd = (*env)->GetStringUTFChars(env, jCmd, NULL);
    if (!cmd) return NULL;

    const char *workDir = NULL;
    if (jWorkDir != NULL) {
        workDir = (*env)->GetStringUTFChars(env, jWorkDir, NULL);
    }

    char **argv = copy_string_array(env, jArgs);
    char **envp = copy_string_array(env, jEnv);

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short) (rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short) (cols > 0 ? cols : 80);

    int masterFd = -1;
    pid_t pid = forkpty(&masterFd, NULL, NULL, &ws);
    if (pid < 0) {
        (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
        if (workDir) (*env)->ReleaseStringUTFChars(env, jWorkDir, workDir);
        free_string_array(argv);
        free_string_array(envp);
        return NULL;
    }

    if (pid == 0) {
        // Child process inside the new PTY session.
        if (workDir != NULL && workDir[0] != '\0') {
            (void) chdir(workDir);
        }
        sigset_t empty;
        sigemptyset(&empty);
        sigprocmask(SIG_SETMASK, &empty, NULL);
        if (envp != NULL && envp[0] != NULL) {
            execve(cmd, argv ? argv : (char *[]){(char *) cmd, NULL}, envp);
        } else {
            execvp(cmd, argv ? argv : (char *[]){(char *) cmd, NULL});
        }
        _exit(127);
    }

    // Parent process.
    int flags = fcntl(masterFd, F_GETFD);
    if (flags >= 0) {
        (void) fcntl(masterFd, F_SETFD, flags | FD_CLOEXEC);
    }

    (*env)->ReleaseStringUTFChars(env, jCmd, cmd);
    if (workDir) (*env)->ReleaseStringUTFChars(env, jWorkDir, workDir);
    free_string_array(argv);
    free_string_array(envp);

    jintArray result = (*env)->NewIntArray(env, 2);
    if (result == NULL) {
        close(masterFd);
        kill(pid, SIGHUP);
        return NULL;
    }
    jint pair[2] = {(jint) masterFd, (jint) pid};
    (*env)->SetIntArrayRegion(env, result, 0, 2, pair);
    return result;
}

JNIEXPORT jint JNICALL
Java_dev_ide_android_terminal_NativePty_nativeSetWindowSize(
    JNIEnv *env,
    jclass clazz,
    jint masterFd,
    jint rows,
    jint cols
) {
    (void) env;
    (void) clazz;
    if (masterFd < 0 || rows <= 0 || cols <= 0) return -1;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short) rows;
    ws.ws_col = (unsigned short) cols;
    return ioctl(masterFd, TIOCSWINSZ, &ws);
}

JNIEXPORT void JNICALL
Java_dev_ide_android_terminal_NativePty_nativeClosePty(
    JNIEnv *env,
    jclass clazz,
    jint childPid
) {
    (void) env;
    (void) clazz;
    if (childPid <= 0) return;
    kill(childPid, SIGHUP);
    int status = 0;
    for (int i = 0; i < 5; i++) {
        pid_t r = waitpid(childPid, &status, WNOHANG);
        if (r == childPid || r < 0) return;
        usleep(20000);
    }
    kill(childPid, SIGTERM);
    usleep(30000);
    if (waitpid(childPid, &status, WNOHANG) == 0) {
        kill(childPid, SIGKILL);
        waitpid(childPid, &status, 0);
    }
}
