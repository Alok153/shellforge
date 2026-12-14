# Experimental APK sandbox

Status: **two isolated slots that host the guest's launcher Activity in a real window.**

The sandbox is a NEXTVM-inspired harness for running an APK in one of two separate Android
processes, `:sandbox_p0` and `:sandbox_p1`, without installing it into Android's package manager.
The Kotlin side, the process isolation, the durable event log, the loopback control bridge and the
UI are complete. The ARM64 runtime, `libshellforge_sandbox.so`, is built from
[`app/src/main/cpp`](../app/src/main/cpp/CMakeLists.txt) with CMake and ByteHook and is bundled in
the APK. It installs libc I/O redirects and a native crash breadcrumb handler; the Kotlin layer
stages the APK read-only, extracts its ARM64 JNI libraries, loads the guest classes/resources and
hosts the guest's launcher Activity.

A non-exported stub Activity (`SandboxStubActivityP0` / `P1`) owns a real task window in each slot
process. Each stub has its own task affinity
(`${applicationId}.sandbox.p0` / `.p1`) and a fresh slot is opened with
`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_MULTIPLE_TASK`, so a guest crash finishes only the sandbox
task and ShellForge stays visible behind it. The persistent notification reuses that task with
`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_SINGLE_TOP | FLAG_ACTIVITY_REORDER_TO_FRONT`, so tapping
it resumes the live guest window instead of creating a second `MainActivity`. A crash replaces the
running notification with a non-ongoing **crashed — tap to view logs** notification that opens
Settings → APK Sandbox; the stub also refuses to reopen a crashed run and redirects to the event
log. `SandboxInstrumentation` wraps
`ActivityThread.mInstrumentation`; when the platform asks it to create the stub, it returns an
instance of the guest launcher Activity instead, so Android's own `performLaunchActivity()` performs
the real `Activity.attach`, theme setup and lifecycle. The guest never needs to be registered with
Android's package manager. `onException()` writes an immediate `guest_crash` event before the
platform teardown.

`SandboxSystemServiceHooks` installs package-rewriting dynamic proxies around the system-service
binders before `Application.onCreate()` and `Activity.onCreate()`. Calls that carry the guest
package are forwarded as ShellForge's package (`com.akn.shellforge`) so system_server's UID
ownership checks pass. Notification channel IDs are namespaced with `sf_guest_`, and notification
permission/channel errors are swallowed after being logged. Notification (`sService` and
`ServiceManager.sCache`), activity, activity-task and package services get dedicated hooks; alarm,
appops, jobscheduler, window, shortcut, autofill, connectivity, location, audio, clipboard, power
and user services are wrapped in the service cache. Guest `startActivity` intents aimed at the
guest package are retargeted to the slot's isolated stub task. Screenshot uses `PixelCopy` on the
hosted guest window with a `decorView.draw(canvas)` fallback, and input dispatches real
`MotionEvent`/`KeyEvent` objects on the slot UI thread. If a framework private field changed on a
future Android release, every stage logs the exact failure and the slot stays alive; it never
crashes ShellForge.

## What works today

- Pick an `.apk` in **Settings → APK Sandbox**, or install it from the guest with
  `shellforge-sandbox install`. The file is copied to app-private cache and its package name,
  label, version, size and minSdk are read with `PackageManager`. It is never installed into the
  system package manager.
- Start **slot P0** (`:sandbox_p0`) or **slot P1** (`:sandbox_p1`). These are separate Android
  processes declared in `AndroidManifest.xml`, not threads or services in the main process.
- The **Sandbox Preview** tab in a project's Files & Sessions panel shows the selected APK, the
  live slot state, memory, recent events, Launch/Stop, and Back/Home/Enter/text controls. It reads
  the same state as Settings and the CLI.
- A device reporting less than 8 GB of RAM gets a confirmation dialog before launch in Settings.
  The CLI and MCP tool require `force`/`--force`; nothing silently starts two slots on a small
  phone.
- Slots stay running when you leave Settings, close Files & Sessions or remove ShellForge from
  Recents. Each active slot is a foreground service with a persistent notification and a **Stop**
  action; `shellforge-sandbox stop <slot|package>` and the UI Stop button do the same. Explicit
  Stop kills the slot process immediately, so JNI threads, mapped files and cached APK handles
  cannot leak.
- The selected APK is staged as `cacheDir/sandbox/selected.apk`: the previous file and temp copy
  are deleted, the new APK is copied, then both `File.setWritable(false, false)` and
  `Os.chmod(path, 0444)` make it strictly read-only before `PathClassLoader` sees it. Android 14's
  Safer Dynamic Code Loading rejects writable dex/APK files, so the stage event records the SDK
  level and whether the read-only step succeeded.
- The APK's `lib/arm64-v8a` shared objects are extracted into
  `<filesDir>/sandbox/<slot>/<package>/lib/arm64-v8a`, marked read-only/executable, and passed as
  the `PathClassLoader` library search path. Apps such as `com.akn.img2svg` can then resolve their
  JNI libraries with `System.loadLibrary` without being installed.
- The guest `PathClassLoader` is parented to the framework `BootClassLoader`, never to ShellForge's
  own app loader. Only `java.*`/`android.*` types are shared; the guest loads all of its own
  `androidx.*`, Compose, Kotlin and third-party classes from `selected.apk`. This is what keeps a
  guest Compose version from resolving a method against ShellForge's R8-minified copy. The
  `classloader` event records `parent=java.lang.BootClassLoader`.
- The manifest's launcher Activity is resolved from `PackageManager.getPackageArchiveInfo` plus a
  small binary-manifest pass for the `MAIN`/`LAUNCHER` filter. `SandboxInstrumentation` returns it
  from `Instrumentation.newActivity()` and, before `onCreate`, swaps in the guest resources,
  class loader, `Application`, `ActivityInfo` and theme. Android's own `performLaunchActivity()`
  then attaches it to the slot's real task window and drives its lifecycle.
- `sandbox_screenshot` captures the hosted guest window with `PixelCopy`; if that returns a
  non-zero result or throws, it draws the decor view into a software canvas. With no package it
  targets the active slot. The CLI saves the PNG to `./.shellforge/sandbox/` and the app keeps a
  copy under `~/.shellforge/crashes/sandbox/snapshots/`, which the UI Snapshots gallery labels
  **Sandbox**.
- `sandbox_input` supports `tap`, `swipe`, `text`, `back`, `home`, `enter` and `keyevent`. Touch
  and key events are constructed and dispatched on the slot's main thread; `text` first tries the
  focused view's input connection, then `KeyCharacterMap` events.
- Every start, hook result, fallback, guest log line and stop is appended to
  `~/.shellforge/crashes/sandbox/events.jsonl` (guest path), shown in both previews and readable
  from the terminal with `cat` or `shellforge-sandbox crash-log`. The Settings panel shows the
  newest event first, and **Clear** removes the event log plus native `native-*.txt` breadcrumbs
  while keeping screenshots.
- The native runtime records its stages (`native_init`, `io_redirect`, `signal_handler`) and the
  Kotlin virtualization records `apk`, `hidden_api`, `native_libs`, `classloader`, `resources`,
  `system_services`, `instrumentation`, `launch`, `activity`, `activity_thread` and `display`.
  Each stage is independently guarded; a private-API change logs `fallback` and leaves the slot
  alive. Every service hook also logs its own `system_service` line. On Android 17+, `hidden_api`
  first calls `HiddenApiBypass.addHiddenApiExemptions("")` (LSPosed 6.2) and records
  `ok via HiddenApiBypass sdk=37`.
- Missing or rejected native hooks are caught inside the slot process. The log records
  `fallback: native hooks unavailable (...)`, the main app is unaffected, and Stop still works.
- A native SIGSEGV/SIGABRT/SIGBUS handler appends a short breadcrumb (`slot`, guest package, PID,
  `signal=6 (SIGABRT)`-style number/name and fault address) under the same crash directory, then
  restores the previous disposition so Android's tombstone/debugger path still runs.

What remains experimental: ActivityThread creates the guest Activity and attaches it to the slot's
real task window. The binder proxies keep UID/package checks and package lookups working, and an
internal guest `startActivity` is retargeted to the slot stub, but the guest is still absent from
the system package manager. A guest that depends on another installed app resolving it, on exact
`PackageManager` signature/permission results, or on one Activity instance per guest screen may
still fall back. Those failures are logged with the exact stage and exception; they do not crash the
main app. The bundled runtime is ARM64, so on an x86_64 device the Kotlin/Java guest window can still
open, but an app that needs its ARM64 JNI libraries will log a native-library load failure instead
of running that code.

## Command and MCP server

`shellforge-sandbox` is installed at `/opt/shellforge/shellforge-sandbox.js` with a symlink at
`/usr/local/bin/shellforge-sandbox`. It talks to the app over a loopback, token-gated bridge
(`~/.shellforge/sandbox/bridge.json`), so it works from a normal guest shell and as a stdio MCP
server.

```sh
shellforge-sandbox status
shellforge-sandbox install ./app-debug.apk
shellforge-sandbox run ./app-debug.apk               # stages and starts the first free slot
shellforge-sandbox run ./app-debug.apk p1
shellforge-sandbox run com.example.app --slot p1
shellforge-sandbox stop com.example.app              # or: all, p0, p1
shellforge-sandbox crash-log com.example.app --limit 40
shellforge-sandbox screenshot                        # active slot, PNG into ./.shellforge/sandbox/
shellforge-sandbox screenshot after-tap.png          # active slot, chosen file name
shellforge-sandbox screenshot com.example.app        # a specific guest
shellforge-sandbox input com.example.app tap 540 1200
shellforge-sandbox input com.example.app text "hello"
shellforge-sandbox mcp
```

`status` prints the active slot, guest package, whether the guest window is attached, and the last
event (including a crash/fallback summary). Every screenshot is also written to
`~/.shellforge/crashes/sandbox/snapshots/`, so the UI gallery can show it next to unit-test
screenshots with a **Sandbox** label.

The MCP tools are `sandbox_install`, `sandbox_run`, `sandbox_stop`, `sandbox_crash_log`,
`sandbox_screenshot`, `sandbox_input` and `sandbox_status`. Chat sessions receive the server
automatically once the tool is installed in the guest.

The bridge is started by the app when the Linux environment is ready. It binds to `127.0.0.1`
only, writes a random token to the private rootfs, and checks the token on every request. It is
not reachable from another app or from the network.

## Native runtime

The ARM64 library is built by `app/src/main/cpp/CMakeLists.txt`. ByteHook is resolved as a Prefab
package (`com.bytedance:bytehook`), and both `libbytehook.so` and its ShadowHook dependency are
packaged into the APK. The Java/Kotlin half lives in
`app/src/main/java/com/termfold/app/sandbox/SandboxVirtualization.kt`; the native JNI entry points
are declared in `SandboxHooks.kt`.

`nativeStart(apkPath, packageName)` runs only inside a `:sandbox_pN` process. It:

1. Verifies the process name and refuses to treat ShellForge's own package as a guest.
2. Creates a per-slot tree under `<app files>/sandbox/<slot>/<package>/`, including the guest's
   `/data/user/0/<package>` and `/data/data/<package>` directories.
3. Initializes ByteHook and hooks `open`, `openat`, `faccessat`, `newfstatat`, `stat`, `mkdirat`,
   `unlinkat`, `renameat` and `readlinkat` with PLT/GOT replacements. A guest path that starts
   with `/data/user/0/<package>` or `/data/data/<package>` is prefixed with the slot root; all
   other paths, including ShellForge's own files, are left untouched.
4. Installs the native signal breadcrumb handler and returns whether the runtime is ready.

`SandboxSlotService` then calls `SandboxVirtualization.install()`: it ensures the APK is
read-only, extracts native libraries, builds a `PathClassLoader` with the library search path and
guest `Resources`, installs the `HiddenApiBypass` exemptions, wraps `ActivityThread.mH` as a
diagnostic, delegates `IActivityManager` through a `Proxy`, and installs `SandboxInstrumentation`.
It resolves the manifest launcher and creates the guest `Application`. The service then starts the
slot's stub Activity; `ActivityThread` asks the wrapper for that class, receives the guest launcher
Activity, attaches it, and `SandboxInstrumentation` swaps in the guest resources/theme/application
before `onCreate`. Every stage has its own `try`/`catch` and writes an event with the SDK level, so
an Android 17 private-field change degrades to a per-stage fallback. The slot's `Messenger` control
channel forwards screenshot/input to the hosted window, with the native JNI display path and the
`SandboxGuestHost` manual attach only as guarded fallbacks.

The main process never loads the hook library.

NEXTVM is Apache-2.0 and its approach was a useful reference:
<https://github.com/TanvirHossain2/NEXTVM>. No NEXTVM source is included here; ByteHook is MIT and
attributed in `THIRD_PARTY_NOTICES.md`.

## Android version changes

The slot process catches every `Throwable` from loading and probing the library. That is the
isolation boundary for Android 17 and later, where framework hook ABIs may change:
`java.lang.UnsatisfiedLinkError`, `SecurityException`, `NoSuchMethodError` and native aborts inside
a hook must not reach the main app. Keep new hook calls behind that boundary and log the SDK level
(already included in every event).

The manifest targets SDK 36. The slot services are `exported="false"` foreground services with
type `specialUse` and a Stop action, so an active guest survives leaving Settings or removing the
task. `DebugCrashReceiver` is exported in both debug and release builds because a signed release
ShellForge must accept reports from debug apps built inside its own Linux home. `onReceive()` is
gated on the user's **Zero-ADB Crash Bridge** setting, caps every incoming string at 64 KB, and only
writes to ShellForge's private crash inbox; when the setting is off it returns before reading or
writing anything.

## Resource model

- Two slots, hard-coded: `SandboxController.SLOT_P0` and `SLOT_P1`.
- Each slot service returns `START_NOT_STICKY`; Android will not resurrect a dead slot.
- `onDestroy` writes a final event and calls `Process.killProcess(Process.myPid())`.
- The selected APK is copied to `cacheDir/sandbox/selected.apk`, made read-only, and replaced on
  the next install. The CLI and the picker share that file. Native libraries are extracted into
  the slot's own `lib/arm64-v8a` directory and are also read-only.
- The selected-APK metadata is persisted at `~/.shellforge/sandbox/selected.json`, so the next app
  start can show it; running slots are intentionally not restored.
- Logs are capped at 256 KB / 400 lines by `SandboxLogStore`.

## Testing checklist (requires a device)

1. Pick a small APK. Confirm label, package and minSdk are shown.
2. Launch P0 and P1 together; verify both rows say Running and two extra PIDs appear under
   `adb shell ps | grep sandbox_p`.
3. Tap Stop on P0; only P0's process exits.
4. Leave Settings and remove ShellForge from Recents; both slots stay running with their
   notifications. Tap the running notification twice; confirm it resumes the same guest task
   instead of creating a second `MainActivity` or task. Tap **Stop** on P1's notification and
   confirm only P1 exits.
5. On a <8 GB device/emulator, verify the confirmation appears before launch, and that the CLI
   refuses without `--force`.
6. Rename `lib/arm64-v8a/libshellforge_sandbox.so` inside the installed APK or use a build
   without it; launch again and confirm the fallback event, no crash, and that the slot still
   reports a clear display error instead of pretending to render.
7. With the bundled runtime, launch, read the stage events, confirm the slot directory under
   `files/sandbox/<slot>/<package>/data/user/0/<package>` is created, and confirm `classloader`
   says `ok ... sdk=<device SDK> ... parent=java.lang.BootClassLoader` with the extracted native
   directory. Check that a guest `Application.onCreate()` failure is logged as a `launch` fallback.
8. Run `shellforge-sandbox screenshot` (no package) and confirm a PNG appears in
   `./.shellforge/sandbox/` and `~/.shellforge/crashes/sandbox/snapshots/`; then run
   `input ... tap`, `text`, `back` and `keyevent` and confirm the guest window reacts. If the host
   cannot attach, the event log must contain an `instrumentation` or `display` fallback with the
   exact exception.
9. On Android 14+ confirm the `apk` event reports a read-only file and `classloader` does not throw
   `SecurityException: Writable dex file`.
10. On Android 17+, repeat steps 6–9 and confirm the per-stage fallback keeps the slot alive,
    especially for `activity`, `hidden_api`, `instrumentation`, `activity_thread` and
    `system_services`. `hidden_api` must say `ok via HiddenApiBypass sdk=37`; `status` must show the
    guest window attached after the first resume.
11. Launch an app that creates notification channels from `Application.onCreate()` (RailWake's
    `AlarmScheduler.ensureChannels` is the reference) and confirm `system_service` lines for
    `notification` are `ok` and the old `Package ... is not owned by uid` exception is absent. The
    channel IDs seen in `dumpsys notification` should start with `sf_guest_`.
12. Force a guest crash (for example a deliberately failing debug build) and confirm `guest_crash`
    is appended to `events.jsonl`, only the sandbox task disappears, and ShellForge remains on
    screen. The notification must change to **`<package> crashed — tap to view logs`**; tapping it
    opens Settings → APK Sandbox with the crash at the top of the newest-first event list. Tapping
    the stale stub must not show `Guest Activity is not prepared yet`. The native breadcrumb should
    say `signal=6 (SIGABRT)` (or the actual signal name) with the fault address.
13. Launch a Compose-heavy APK such as `com.akn.img2svg` and confirm the old
    `NoSuchMethodError: ProvideAndroidCompositionLocals ... appears in com.akn.shellforge/base.apk`
    is gone and the guest UI renders from its own bundled Compose libraries. Verify the
    `classloader` event says `parent=java.lang.BootClassLoader`.
