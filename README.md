<p align="center">
  <img src="tools/brand/icon-512.png" width="112" alt="ShellForge icon: an orange anvil with a carved terminal prompt">
</p>

<h1 align="center">ShellForge</h1>

<p align="center">
  <b>A real Debian terminal and AI coding agents on Android, forged for one device.</b><br>
  Claude Code, Codex, Gemini CLI, OpenCode, Pi and more, inside real Linux projects.<br>
  No root. No laptop. No cloud IDE.
</p>

<p align="center">
  <img alt="Android 8+" src="https://img.shields.io/badge/Android-8.0%2B-3ddc84">
  <img alt="arm64 and x86_64" src="https://img.shields.io/badge/ABI-arm64%20%7C%20x86__64-555">
  <a href="LICENSE"><img alt="Apache-2.0" src="https://img.shields.io/badge/license-Apache--2.0-blue"></a>
</p>

ShellForge packages a persistent Debian 13 userland, a real PTY terminal and an ACP client in one
Android app. Projects are ordinary directories under `~/projects`, so `apt`, `git`, `python`,
`node` and the coding agents behave the way they do on a PC. Everything stays in app-private
storage; nothing needs root, and the app never touches shared storage unless you pick a file.

The package is `com.akn.shellforge`, built by **Forge Factory / AKN**. ShellForge is derived from
[TermFold](https://github.com/Bibarud/TermFold) under Apache-2.0; see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Highlights

- **Real Linux, not a toy shell.** Debian 13 "trixie-slim" unpacked once, with PRoot, `/dev/shm`,
  a CA bundle and a hard-link shim so dpkg, npm, pip, git and tar work unchanged.
- **Projects are folders.** Every shell or agent session starts in its project directory. Long
  paths, symlinks, executables and file permissions survive.
- **Native agent UI.** An ACP client speaks JSON-RPC to the agent's stdio and renders messages,
  tool calls, diffs, approvals and terminals in Compose.
- **Wireless ADB, testing and crash inbox.** Pair with another phone from Settings, run the
  zero-ADB bridge on debug builds, and read durable crash reports from the guest home.
- **Free AI Hub.** Live OpenRouter and NVIDIA NIM catalogs, free-model filtering and one-tap
  OpenCode/Pi presets.
- **Experimental APK sandbox.** Two isolated process slots with a RAM guard, durable logs, a
  CLI/MCP bridge and a Sandbox Preview panel; clean fallback when native hooks are unavailable.
- **Linux desktop apps.** Install `.deb` packages, AppImages and catalog apps, run X11/Openbox
  desktops, pin launchers to the home screen, and accelerate ARM64 graphics with VirGL.
- **Tiled terminal workspaces.** Numbered shells share one project view in 1–4 tiles, with a
  plain `+` shell, inline rename and command editing, and a focused-tile border.
- **Themes and onboarding.** App-wide palettes including AMOLED, an Arabic/RTL terminal toggle,
  a Debian mirror editor that preserves signing keys, and a replayable five-step tour.

## Free AI Hub and NVIDIA NIM

Settings → **Free AI Hub** discovers free text models from OpenRouter, public tracker READMEs,
GitHub and npm, and refreshes in the background every 12 hours. The **Free Models** tab has two
sources:

| Source | Key | Endpoint |
| --- | --- | --- |
| OpenRouter | `OPENROUTER_API_KEY` | `https://openrouter.ai/api/v1` |
| NVIDIA NIM | `NVIDIA_API_KEY` (`nvapi-…`) | `https://integrate.api.nvidia.com/v1` |

Add either key once in **Settings → API keys**. Keys are written to `~/.shellforge/env.sh` inside
the Linux home, with owner-only permissions; they are never compiled into the APK or committed to
the repository. On a device with no key, tapping `OC` or `Pi` opens a dialog with a direct route to
the API-key section and to the provider's key page instead of creating a broken session.

The NVIDIA tab ships with a curated fallback list (Nemotron 3.5 Lightning, Nemotron 3 Ultra,
DeepSeek V4 Flash, Kimi K3, GPT-OSS 120B and Llama 3.3 70B) and merges NVIDIA's live `/v1/models`
answer when a key is present. Choosing a NIM model writes two small private configs under
`~/.shellforge/nvidia/` and starts the tool with `OPENCODE_CONFIG` or `PI_CODING_AGENT_DIR`. Your
existing OpenCode/Pi configuration is left untouched.

The strip at the top of the hub explains the three-step flow: save a key, tap `OC`/`Pi` (or copy
the model ID), then start the new session from Folders. It can be dismissed and reopened.

## Linux apps and tiled sessions

**Apps** installs software from the Debian archive or a local `.deb`/AppImage, remembers an
executable name, and opens graphical programs in their own Android task with X11, Openbox and
touch controls. ARM64 devices use the bundled VirGL server when it works and fall back to software
rendering otherwise; pinned apps appear on the home screen and can be removed without touching
your files.

Inside a project, terminal sessions are numbered and can share the screen in 1–4 tiles. The
active tile has an accent border; edit or rename a session from its options menu, and use `+`
for a plain shell. Sessions and their commands are restored with the project, and the extra keys
bar, Arabic shaping and theme colours apply to every tile.

## Experimental APK sandbox

**Settings → APK Sandbox** is explicitly experimental. It copies a picked APK into app-private
cache, reads its manifest, and can start it in one of two real isolated processes:

- `:sandbox_p0`
- `:sandbox_p1`

Each slot has its own Start/Stop control and keeps running as a foreground service with a **Stop**
notification when you leave the screen. Devices reporting less than 8 GB of RAM get a warning
before the first launch. Events are appended to `~/.shellforge/crashes/sandbox/events.jsonl` and
shown in the screen.

The same slots are exposed to agents as `shellforge-sandbox`, a command and stdio MCP server
(`/opt/shellforge/shellforge-sandbox.js`, symlinked from `/usr/local/bin/shellforge-sandbox`). It
provides `sandbox_install`, `sandbox_run`, `sandbox_stop`, `sandbox_crash_log`,
`sandbox_screenshot`, `sandbox_input` and `sandbox_status` through a loopback, token-gated bridge.
`sandbox_run` accepts an APK path or an installed package, `sandbox_screenshot` defaults to the
active slot and keeps a copy in the gallery, and `sandbox_status` reports window attachment and the
last event. A **Sandbox Preview** tab in a project's Files & Sessions panel shows the same state
with live frame polling, Launch/Stop and Back/Home/Enter/text controls; closing the panel does not
stop the slots.

Full APK virtualization remains experimental. The ARM64 runtime,
`lib/arm64-v8a/libshellforge_sandbox.so`, is built from [`app/src/main/cpp`](app/src/main/cpp) with CMake and
[ByteHook](https://github.com/bytedance/bhook), and ships in the APK together with
`libbytehook.so`. It redirects the guest package's `/data/user/0/<pkg>` and `/data/data/<pkg>`
paths into a per-slot tree, installs a native crash breadcrumb handler, and exposes the JNI
entry points used by the slot process. The Kotlin layer then stages the APK strictly read-only,
extracts the APK's `lib/arm64-v8a` native libraries, loads the guest classes and resources, and
hosts the guest's launcher Activity through `ActivityThread.mInstrumentation` in the slot's real
task window. Before guest code runs, `SandboxSystemServiceHooks` rewrites the virtual package to
ShellForge's on binder calls (notification, activity, activity-task, package and the cached service
binders) so UID-ownership checks pass and package queries read the staged APK. The guest
`PathClassLoader` is parented to the framework `BootClassLoader`, so guest Compose/Kotlin/androidx
classes come from the selected APK and cannot collide with ShellForge's R8-minified copies. Each
stub owns a dedicated task affinity, so a guest crash closes only the sandbox task;
`SandboxInstrumentation.onException` records the crash before teardown, and a crash replaces the
running notification with a **tap to view logs** entry that opens the sandbox event screen.
Screenshot uses `PixelCopy`
on that live window (with a `decorView.draw(canvas)` fallback), and input dispatches real
`MotionEvent`/`KeyEvent` objects on the slot UI thread. If the host cannot be attached,
screenshot/input return a clear error and the slot log records the exact fallback rather
than a fabricated frame. Every stage is
logged to `~/.shellforge/crashes/sandbox/events.jsonl`; a missing library, a blocked `dlopen`, or a
changed Android hook ABI falls back inside the slot process and cannot crash the main app. See
[docs/SANDBOX.md](docs/SANDBOX.md), the NEXTVM attribution in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), and the ByteHook MIT notice there.

## Build

Requirements:

- JDK 17
- Android SDK with platform 36 and build-tools
- Android NDK `30.0.16248370`, CMake 3.22+ and Ninja for the ARM64 sandbox runtime
- An `arm64-v8a` device/emulator (minSdk 26); `x86_64` builds the app but the bundled sandbox
  runtime is ARM64-only for now

```sh
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

The release APK is written to `app/build/outputs/apk/release/`. Both build types are signed when a
keystore is available; `dist/` is only a local release staging folder and is ignored by git.

The NDK installed in this TermFold/PRoot checkout is an Android-host build whose clang cannot run
inside the Debian guest. `local.properties` therefore sets `shellforge.hostClangFallback=true`,
which makes CMake use the NDK's sysroot, prefab libraries and CRT with the host's native clang and
lld. Leave the flag unset on a normal developer machine; the NDK toolchain is used unchanged.

### Signing (never committed)

Signing reads, in order, `Sign_Key/keystore.properties` (beside this repository),
`local.properties`, or environment variables. Nothing is hard-coded in Gradle.

```properties
# Sign_Key/keystore.properties or local.properties
storeFile=New_Key_XXXX.p12
storePassword=…
keyAlias=…
keyPassword=…
storeType=PKCS12
```

CI equivalents: `SHELLFORGE_KEYSTORE_FILE`, `SHELLFORGE_STORE_PASSWORD`,
`SHELLFORGE_KEY_ALIAS`, `SHELLFORGE_KEY_PASSWORD`. Without them the release task still compiles
unsigned. Verify a signed build with:

```sh
apksigner verify --print-certs dist/ShellForge-<version>-release.apk
```

### Versioning

The single source of truth is [`version.properties`](version.properties):

```properties
VERSION_MAJOR=2
VERSION_MINOR=5
VERSION_PATCH=0
VERSION_CODE=2500
```

Debug builds append `-dev.<git commit count>` automatically, so two test builds are easy to tell
apart. Every release build allocates a fresh version and writes it back before assembling:

```sh
./gradlew :app:assembleRelease
```

That turns a baseline of `2.5.0` / `2500` into the release APK `2.5.1` / `2501`, and the file is
left ready for the next release. Settings → About always shows the version baked into the running
APK (`BuildConfig.VERSION_NAME`).

## Project layout

```text
ShellForge (Kotlin, Jetpack Compose)
  ├── Terminal: Termux terminal emulator + view on a real PTY
  ├── ACP client: JSON-RPC over the agent's stdio, rendered natively
  └── PRoot (userspace chroot, from nativeLibraryDir)
        └── Debian 13 base image, unpacked into app storage, persistent
              └── bash, apt, git, python, node, the agents…
```

`docs/SHELL-NOTES.md` records the platform restrictions worked around along the way (W^X on app
storage, seccomp, hard links, CA bundles and more).

## Tests

```sh
./gradlew :app:testDebugUnitTest
```

Unit tests cover the catalog parsers, env vault, PRoot command construction, crash storage, update
checks, markdown rendering and related core logic. Robolectric/Roborazzi UI snapshot tests are
included; a missing device is not required for the JVM test task.

## Security

- API keys and signing material are ignored by git (`.env*`, `*.jks`, `*.keystore`, `*.p12`,
  `keystore.properties`, `signing.properties`, `local.properties`, `Sign_Key/`).
- Provider keys are stored only in the guest's `~/.shellforge/env.sh` and passed to tools through
  the environment.
- Fetched runtime images are not committed; the scripts that produce them are. The ARM64 sandbox
  runtime is source code under `app/src/main/cpp/` and is built with the NDK, not downloaded.
- The `DebugCrashReceiver` is exported in both debug and release builds so a signed ShellForge can
  receive reports from debug APKs, but it does nothing unless the **Zero-ADB Crash Bridge**
  setting is on. It accepts only bounded (64 KB per field) crash text on the documented
  `${applicationId}.DEBUG_CRASH_REPORT` intent, stores the report in app-private storage and never
  executes intent data.

## License

Apache License 2.0. See [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
ShellForge is not affiliated with Google, NVIDIA, OpenRouter, TermFold, NEXTVM or the agent vendors.
