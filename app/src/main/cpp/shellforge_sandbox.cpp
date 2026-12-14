// ShellForge sandbox native runtime.
//
// This library is loaded only inside a :sandbox_p0 / :sandbox_p1 process. It initializes ByteHook,
// redirects the guest package's data paths into a per-slot directory with PLT/GOT hooks, and
// writes a crash breadcrumb from a native signal handler. The Kotlin side owns class loading,
// guest resources and the guarded framework hooks; every stage reports success or a fallback to
// ~/.shellforge/crashes/sandbox/events.jsonl.
//
// ByteHook is MIT-licensed; see THIRD_PARTY_NOTICES.md.

#include <jni.h>

#include <android/api-level.h>
#include <android/log.h>
#include <bytehook.h>

#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#ifndef O_TMPFILE
#define O_TMPFILE 0
#endif

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

namespace {

constexpr const char *kTag = "ShellForgeSandbox";
constexpr const char *kHookVersion = "1.0.0";

JavaVM *g_vm = nullptr;
jclass g_hooks_class = nullptr;
jmethodID g_log_method = nullptr;

char g_slot[64] = {0};
char g_guest_pkg[256] = {0};
char g_slot_root[PATH_MAX] = {0};
char g_crash_dir[PATH_MAX] = {0};
int g_crash_fd = -1;

bool g_started = false;
int g_signal_count = 0;
constexpr int kSignals[] = {SIGSEGV, SIGABRT, SIGBUS};
struct sigaction g_old_actions[3] = {};

void log_stage(const char *stage, const char *format, ...) {
    if (g_vm == nullptr || g_hooks_class == nullptr || g_log_method == nullptr) return;

    char message[1024];
    va_list args;
    va_start(args, format);
    vsnprintf(message, sizeof(message), format, args);
    va_end(args);

    JNIEnv *env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    if (env != nullptr) {
        jstring stage_string = env->NewStringUTF(stage);
        jstring message_string = env->NewStringUTF(message);
        if (stage_string != nullptr && message_string != nullptr) {
            env->CallStaticVoidMethod(g_hooks_class, g_log_method, stage_string, message_string);
        }
        if (stage_string != nullptr) env->DeleteLocalRef(stage_string);
        if (message_string != nullptr) env->DeleteLocalRef(message_string);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (attached) g_vm->DetachCurrentThread();
}

void make_dirs(const char *path) {
    if (path == nullptr || *path == '\0') return;
    char buffer[PATH_MAX];
    snprintf(buffer, sizeof(buffer), "%s", path);
    for (char *p = buffer + 1; *p != '\0'; ++p) {
        if (*p != '/') continue;
        *p = '\0';
        ::mkdir(buffer, 0770);
        *p = '/';
    }
    ::mkdir(buffer, 0770);
}

bool read_process_name(char *out, size_t out_size) {
    if (out == nullptr || out_size == 0) return false;
    out[0] = '\0';
    int fd = ::open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = ::read(fd, out, out_size - 1);
    ::close(fd);
    if (n <= 0) return false;
    out[n] = '\0';
    return true;
}

// The hooks rewrite paths by prefix, so a guest whose package is ShellForge itself would also
// rewrite the service's own crash/log writes into the sandbox. Refuse that combination: the host
// app's private files are never part of a guest's redirected tree.
bool guest_is_host_app(const char *apk_path, const char *package_name) {
    const char *markers[] = {"/data/user/0/", "/data/data/"};
    for (const char *marker : markers) {
        const char *start = strstr(apk_path, marker);
        if (start == nullptr) continue;
        start += strlen(marker);
        const char *slash = strchr(start, '/');
        size_t length = slash == nullptr ? strlen(start) : static_cast<size_t>(slash - start);
        return length == strlen(package_name) &&
               strncmp(start, package_name, length) == 0;
    }
    return false;
}

bool prepare_paths(const char *apk_path, const char *package_name) {
    if (apk_path == nullptr || package_name == nullptr) return false;
    if (guest_is_host_app(apk_path, package_name)) {
        log_stage("native_init", "refused: guest package %s is the host app", package_name);
        return false;
    }

    char process[256] = {0};
    if (!read_process_name(process, sizeof(process))) {
        log_stage("native_init", "refused: cannot read /proc/self/cmdline");
        return false;
    }
    const char *slot = strrchr(process, ':');
    slot = slot == nullptr ? "" : slot + 1;
    if (strcmp(slot, "sandbox_p0") != 0 && strcmp(slot, "sandbox_p1") != 0) {
        log_stage("native_init", "refused: process %s is not a sandbox slot", process);
        return false;
    }
    snprintf(g_slot, sizeof(g_slot), "%s", slot);
    snprintf(g_guest_pkg, sizeof(g_guest_pkg), "%s", package_name);

    // selected.apk lives at <appRoot>/cache/sandbox/selected.apk. The app root is stable for the
    // install, so the slot tree lives beside the real files directory, not in the APK cache.
    const char *cache = strstr(apk_path, "/cache/");
    if (cache == nullptr) {
        log_stage("native_init", "cannot derive app root from APK path %s", apk_path);
        return false;
    }
    char app_root[PATH_MAX];
    size_t app_root_len = static_cast<size_t>(cache - apk_path);
    if (app_root_len == 0 || app_root_len >= sizeof(app_root)) {
        log_stage("native_init", "APK path has an unusable app root: %s", apk_path);
        return false;
    }
    memcpy(app_root, apk_path, app_root_len);
    app_root[app_root_len] = '\0';

    char slot_root[PATH_MAX];
    int n = snprintf(
        slot_root,
        sizeof(slot_root),
        "%s/files/sandbox/%s/%s",
        app_root,
        slot,
        package_name
    );
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(slot_root)) return false;
    snprintf(g_slot_root, sizeof(g_slot_root), "%s", slot_root);

    char guest_dir[PATH_MAX];
    snprintf(guest_dir, sizeof(guest_dir), "%s/data/user/0/%s", slot_root, package_name);
    make_dirs(guest_dir);
    snprintf(guest_dir, sizeof(guest_dir), "%s/data/data/%s", slot_root, package_name);
    make_dirs(guest_dir);

    // The guest home is the app's PRoot rootfs. Keeping the breadcrumb there means the CLI's
    // crash-log command and the terminal see it without a second storage bridge.
    snprintf(
        g_crash_dir,
        sizeof(g_crash_dir),
        "%s/files/linux/rootfs/root/.shellforge/crashes/sandbox",
        app_root
    );
    make_dirs(g_crash_dir);

    char crash_file[PATH_MAX];
    snprintf(
        crash_file,
        sizeof(crash_file),
        "%s/native-%s-%d.txt",
        g_crash_dir,
        g_slot,
        static_cast<int>(::getpid())
    );
    g_crash_fd = ::open(crash_file, O_CREAT | O_WRONLY | O_APPEND | O_CLOEXEC, 0600);
    if (g_crash_fd >= 0) {
        char line[256];
        int n = snprintf(
            line,
            sizeof(line),
            "ShellForge sandbox native crash breadcrumb\nslot=%s\npackage=%s\npid=%d\n",
            g_slot,
            g_guest_pkg,
            static_cast<int>(::getpid())
        );
        if (n > 0) {
            ssize_t ignored = ::write(g_crash_fd, line, static_cast<size_t>(n));
            (void) ignored;
        }
    }
    return true;
}

const char *redirect_path(const char *path, char *out, size_t out_size) {
    if (path == nullptr || out == nullptr || g_slot_root[0] == '\0' || g_guest_pkg[0] == '\0') {
        return path;
    }
    const char *prefixes[] = {"/data/user/0/", "/data/data/"};
    const size_t package_len = strlen(g_guest_pkg);
    for (const char *prefix : prefixes) {
        const size_t prefix_len = strlen(prefix);
        if (strncmp(path, prefix, prefix_len) != 0) continue;
        const char *rest = path + prefix_len;
        if (strncmp(rest, g_guest_pkg, package_len) != 0) continue;
        const char next = rest[package_len];
        if (next != '/' && next != '\0') continue;
        int n = snprintf(out, out_size, "%s%s", g_slot_root, path);
        if (n > 0 && static_cast<size_t>(n) < out_size) return out;
        return path;
    }
    return path;
}

const char *signal_name(int signal_number) {
    switch (signal_number) {
        case SIGSEGV:
            return "SIGSEGV";
        case SIGABRT:
            return "SIGABRT";
        case SIGBUS:
            return "SIGBUS";
        default:
            return "SIGUNKNOWN";
    }
}

void crash_handler(int signal_number, siginfo_t *info, void *) {
    if (g_crash_fd >= 0) {
        char line[512];
        int n = snprintf(
            line,
            sizeof(line),
            "\nsignal=%d (%s)\ncode=%d\nfault_address=%p\nslot=%s\npackage=%s\n",
            signal_number,
            signal_name(signal_number),
            info != nullptr ? info->si_code : 0,
            info != nullptr ? info->si_addr : nullptr,
            g_slot,
            g_guest_pkg
        );
        if (n > 0) {
            ssize_t ignored = ::write(g_crash_fd, line, static_cast<size_t>(n));
            (void) ignored;
        }
        ::fsync(g_crash_fd);
    }
    // Let Android's tombstone/debugger path run with the original disposition instead of
    // swallowing the fault in the sandbox process.
    for (size_t i = 0; i < sizeof(kSignals) / sizeof(kSignals[0]); ++i) {
        if (kSignals[i] == signal_number) {
            ::sigaction(signal_number, &g_old_actions[i], nullptr);
            break;
        }
    }
    ::raise(signal_number);
}

void install_signal_handlers() {
    struct sigaction action = {};
    action.sa_sigaction = crash_handler;
    action.sa_flags = SA_SIGINFO;
    sigemptyset(&action.sa_mask);
    for (size_t i = 0; i < sizeof(kSignals) / sizeof(kSignals[0]); ++i) {
        if (::sigaction(kSignals[i], nullptr, &g_old_actions[i]) != 0) continue;
        if (::sigaction(kSignals[i], &action, nullptr) == 0) ++g_signal_count;
    }
    log_stage("signal_handler", "installed %d/%zu native signal handlers", g_signal_count,
              sizeof(kSignals) / sizeof(kSignals[0]));
}

// ---- PLT/GOT I/O hooks -------------------------------------------------------------------------

int proxy_open(const char *path, int flags, ...) {
    BYTEHOOK_STACK_SCOPE();
    int mode = 0;
    if ((flags & O_CREAT) != 0 || (flags & O_TMPFILE) != 0) {
        va_list args;
        va_start(args, flags);
        mode = va_arg(args, int);
        va_end(args);
    }
    char redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(proxy_open, redirect_path(path, redirected, sizeof(redirected)), flags, mode);
}

int proxy_openat(int dirfd, const char *path, int flags, ...) {
    BYTEHOOK_STACK_SCOPE();
    int mode = 0;
    if ((flags & O_CREAT) != 0 || (flags & O_TMPFILE) != 0) {
        va_list args;
        va_start(args, flags);
        mode = va_arg(args, int);
        va_end(args);
    }
    char redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(proxy_openat, dirfd, redirect_path(path, redirected, sizeof(redirected)), flags, mode);
}

int proxy_faccessat(int dirfd, const char *path, int mode, int flags) {
    BYTEHOOK_STACK_SCOPE();
    char redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(proxy_faccessat, dirfd, redirect_path(path, redirected, sizeof(redirected)), mode, flags);
}

int proxy_newfstatat(int dirfd, const char *path, struct stat *buffer, int flags) {
    BYTEHOOK_STACK_SCOPE();
    char redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(proxy_newfstatat, dirfd, redirect_path(path, redirected, sizeof(redirected)), buffer, flags);
}

int proxy_stat(const char *path, struct stat *buffer) {
    BYTEHOOK_STACK_SCOPE();
    char redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(proxy_stat, redirect_path(path, redirected, sizeof(redirected)), buffer);
}

int proxy_mkdirat(int dirfd, const char *path, mode_t mode) {
    BYTEHOOK_STACK_SCOPE();
    char redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(proxy_mkdirat, dirfd, redirect_path(path, redirected, sizeof(redirected)), mode);
}

int proxy_unlinkat(int dirfd, const char *path, int flags) {
    BYTEHOOK_STACK_SCOPE();
    char redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(proxy_unlinkat, dirfd, redirect_path(path, redirected, sizeof(redirected)), flags);
}

int proxy_renameat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) {
    BYTEHOOK_STACK_SCOPE();
    char old_redirected[PATH_MAX];
    char new_redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(
        proxy_renameat,
        olddirfd,
        redirect_path(oldpath, old_redirected, sizeof(old_redirected)),
        newdirfd,
        redirect_path(newpath, new_redirected, sizeof(new_redirected))
    );
}

ssize_t proxy_readlinkat(int dirfd, const char *path, char *buffer, size_t size) {
    BYTEHOOK_STACK_SCOPE();
    char redirected[PATH_MAX];
    return BYTEHOOK_CALL_PREV(proxy_readlinkat, dirfd, redirect_path(path, redirected, sizeof(redirected)), buffer, size);
}

int install_io_hook(const char *symbol, void *replacement) {
    bytehook_stub_t stub = bytehook_hook_all("libc.so", symbol, replacement, nullptr, nullptr);
    if (stub != nullptr) {
        log_stage("io_redirect", "hook %s installed", symbol);
        return 1;
    }
    log_stage("io_redirect", "hook %s unavailable (symbol not exported or blocked)", symbol);
    return 0;
}

int install_io_hooks() {
    int installed = 0;
    installed += install_io_hook("open", reinterpret_cast<void *>(proxy_open));
    installed += install_io_hook("openat", reinterpret_cast<void *>(proxy_openat));
    installed += install_io_hook("faccessat", reinterpret_cast<void *>(proxy_faccessat));
    installed += install_io_hook("newfstatat", reinterpret_cast<void *>(proxy_newfstatat));
    installed += install_io_hook("stat", reinterpret_cast<void *>(proxy_stat));
    installed += install_io_hook("mkdirat", reinterpret_cast<void *>(proxy_mkdirat));
    installed += install_io_hook("unlinkat", reinterpret_cast<void *>(proxy_unlinkat));
    installed += install_io_hook("renameat", reinterpret_cast<void *>(proxy_renameat));
    installed += install_io_hook("readlinkat", reinterpret_cast<void *>(proxy_readlinkat));
    log_stage("io_redirect", "%d/9 libc I/O symbols hooked; guest root=%s", installed, g_slot_root);
    return installed;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_termfold_app_sandbox_SandboxHooks_nativeVersion(JNIEnv *env, jclass) {
    char version[96];
    snprintf(version, sizeof(version), "%s+bytehook-%s", kHookVersion, bytehook_get_version());
    return env->NewStringUTF(version);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_termfold_app_sandbox_SandboxHooks_nativeStart(
    JNIEnv *env,
    jclass clazz,
    jstring apk_path,
    jstring package_name
) {
    if (g_started) return JNI_TRUE;
    if (apk_path == nullptr || package_name == nullptr) return JNI_FALSE;

    if (g_hooks_class == nullptr) {
        jclass local = env->GetObjectClass(clazz);
        if (local == nullptr) return JNI_FALSE;
        g_hooks_class = static_cast<jclass>(env->NewGlobalRef(local));
        env->DeleteLocalRef(local);
    }
    if (g_hooks_class != nullptr && g_log_method == nullptr) {
        g_log_method = env->GetStaticMethodID(
            g_hooks_class,
            "logFromNative",
            "(Ljava/lang/String;Ljava/lang/String;)V"
        );
        if (g_log_method == nullptr) env->ExceptionClear();
    }

    const char *apk = env->GetStringUTFChars(apk_path, nullptr);
    const char *package = env->GetStringUTFChars(package_name, nullptr);
    if (apk == nullptr || package == nullptr) {
        if (apk != nullptr) env->ReleaseStringUTFChars(apk_path, apk);
        if (package != nullptr) env->ReleaseStringUTFChars(package_name, package);
        return JNI_FALSE;
    }
    bool prepared = prepare_paths(apk, package);
    env->ReleaseStringUTFChars(apk_path, apk);
    env->ReleaseStringUTFChars(package_name, package);
    if (!prepared) return JNI_FALSE;

    log_stage("native_init", "loading in %s pid=%d sdk=%d", g_slot,
              static_cast<int>(::getpid()), android_get_device_api_level());

    if (bytehook_init(BYTEHOOK_MODE_AUTOMATIC, false) != 0) {
        log_stage("native_init", "bytehook_init failed");
        return JNI_FALSE;
    }
    log_stage("native_init", "ByteHook %s initialized in %s", bytehook_get_version(), g_slot);

    install_io_hooks();
    install_signal_handlers();
    g_started = true;
    log_stage("native_init", "native runtime ready in %s", g_slot);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_termfold_app_sandbox_SandboxHooks_nativeScreenshot(JNIEnv *, jclass) {
    // No native display is attached by this hook pass. Returning null keeps the UI honest
    // instead of drawing a fabricated frame.
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_termfold_app_sandbox_SandboxHooks_nativeInput(JNIEnv *, jclass, jstring, jstring) {
    // Input needs a guest display/input queue; neither exists until the ActivityThread launch
    // path is validated on a device. The Kotlin caller translates null into a clear message.
    return nullptr;
}
