---
name: shellforge-android-test
description: Test Android app UI screens and collect real-device crashes without an emulator, ADB, or Developer Options. Use Robolectric 4.18.1 + Roborazzi to render PNG screenshots on this phone, and AKN Foundry's zero-ADB debug bridge to read crashes from installed debug builds.
---

# AKN Foundry Android testing (zero ADB)

AKN Foundry can test Android apps entirely on this phone:

- **Layer 1 — Robolectric + Roborazzi:** runs `testDebugUnitTest` with native Linux aarch64
  graphics, renders Activities/Compose screens to PNG, and reports JUnit failures.
- **Layer 2 — zero-ADB crash bridge:** a debug-only ContentProvider in the target app sends
  crashes to AKN Foundry with an explicit broadcast. No INTERNET permission, no ADB, no Developer
  Options.

With MCP tools available, use `android_test_init`, `android_test_run`,
`android_test_screenshots`, `android_device_crashes`, and `android_test_bridge`. Otherwise use
the `shellforge-android-test` command.

## First run in a project

```sh
cd /root/projects/MyApp
shellforge-android-test init
shellforge-android-test run --filter "*ShellForgeSmokeTest"
```

`init` edits the application module's `build.gradle(.kts)` between
`// ShellForge android-test:start` and `// ShellForge android-test:end`:

- `org.robolectric:robolectric:4.18.1`
- Roborazzi `1.81.0` (and `roborazzi-compose` when Compose is present)
- `androidx.test:core` and `androidx.test.ext:junit`
- `androidx.compose.ui:ui-test-junit4` + `ui-test-manifest` when Compose is present

It also adds a smoke test that launches the launcher Activity and saves
`app/build/outputs/roborazzi/ShellForgeSmokeTest-launch.png`. Re-running `init` is safe.

## Reading the results

`run` prints passed/failed counts, exact failing test names, trimmed stack traces, and paths to
new PNGs. Look at the images with the Read tool (or the UI Snapshots viewer in Files/Preview).

```sh
shellforge-android-test screenshots /root/projects/MyApp
```

Useful flags:

```sh
shellforge-android-test run /root/projects/MyApp --filter "com.example.MainTest"
shellforge-android-test screenshots /root/projects/MyApp --limit 10
```

The run uses `-Djava.io.tmpdir=$HOME/.cache/robo-tmp` (and the generated test task repeats it),
so PRoot's `/tmp` does not fill up. Roborazzi records on every run because the scaffold sets
`roborazzi.test.record=true`.

## Real-device crashes (opt-in)

1. Turn on **Settings → Device testing → Android Testing & Debug → Auto-inject Zero-ADB Crash
   Bridge into Debug APKs**, or run:

   ```sh
   shellforge-android-test enable-bridge
   ```

2. Rebuild and install a **debug** APK. The bridge is a Gradle init script linked at
   `~/.gradle/init.d/shellforge-crash-bridge.gradle`; it adds `src`/manifest entries to the
   debug variant only. Release builds are never modified.
3. Run the app until it crashes. AKN Foundry writes
   `~/.shellforge/crashes/<package>/latest.json` and `history.jsonl` (last 20), and posts a
   notification.
4. Read it:

   ```sh
   shellforge-android-test crashes com.example.app
   shellforge-android-test crashes --limit 20
   ```

The provider captures the stack trace and `logcat -d -t 80 --pid=<own pid>` (its own process
only; zero permissions). If the phone blocks own-process logcat, the stack trace still arrives.

## Rules

- Prefer `init`/`run` for UI checks; do not install an emulator or ask for ADB.
- Enabling the crash bridge is opt-in. Never edit release build types or release manifests.
- Do not put real secrets in test data. Crash reports may contain app log lines; treat them as
  private.
- If a generated smoke test fails because the app needs login, intents, or a custom test runner,
  write a focused test next to it instead of changing app code.
