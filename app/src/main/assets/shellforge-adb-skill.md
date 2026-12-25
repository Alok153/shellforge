---
name: shellforge-adb
description: Use AKN Foundry's ADB tools to install, launch, inspect crashes, screenshot and drive an Android app on a real test phone over Wi-Fi or hotspot, or on this device through localhost. Use when testing an APK or Android UI, reproducing a crash, or checking that a change works on a device.
---

# AKN Foundry ADB

AKN Foundry can drive an Android test device from inside its Debian environment. The tools are
`shellforge-adb` (a command and a stdio MCP server) and the **ADB Test Device** screen in Settings.

With MCP tools available (`adb_status`, `adb_install`, `adb_launch`, ...) use those. Otherwise use
the command:

```sh
shellforge-adb status                         # devices, model and Android version
shellforge-adb install app-debug.apk          # adb install -r -g; exact INSTALL_FAILED_… reason on failure
shellforge-adb launch com.example.app         # clears logcat, then launches
shellforge-adb crashes com.example.app        # FATAL EXCEPTION, native DEBUG, app PID errors
shellforge-adb ui                             # visible/interactive elements with center=(x, y)
shellforge-adb screenshot                     # ./.shellforge/adb/screenshot-….png
shellforge-adb tap 540 1200
shellforge-adb swipe 540 1900 540 500 300
shellforge-adb text "hello world"
shellforge-adb back | home | enter
shellforge-adb keyevent KEYCODE_TAB
shellforge-adb app-data com.example.app "ls -la files"   # debug builds only (run-as)
```

## Before the first command

The user must pair and connect once from **Settings → Device testing → ADB Test Device**:

- **Remote device (recommended)**: a second phone on the same Wi-Fi network or hotspot. Open
  Developer options → Wireless debugging on that phone. AKN Foundry finds the pairing and
  connection services; enter the pairing port and six-digit code, pair, then connect with the
  connection port.
- **This device (localhost)**: the phone running AKN Foundry. Open Developer options → Wireless
  debugging, tap “Pair device with pairing code”, and enter the port and code. Use “Float this
  screen” to keep the pairing fields visible while Android's settings are open.

ADB installs itself on first use (Debian's `adb` package, still named `android-tools-adb` on older
releases). The ADB key lives in `~/.android` inside the persistent Linux environment, so pairing
survives app restarts. If a connection drops after the phone sleeps, reconnect from the same
screen (the last address is remembered).

## How to test a change

1. `adb_status` — make sure the intended device is connected and unlocked.
2. `adb_install` the debug APK. If it fails, read the `INSTALL_FAILED_…` reason instead of
   guessing; a version downgrade, missing native ABI or signature mismatch each need a different
   fix.
3. `adb_launch` the package (or pass an explicit activity). It clears logcat first, so the next
   crash read is about this launch.
4. `adb_crashes` after the flow. Look for `FATAL EXCEPTION`, the `Process:` line, the exception
   stack, and native `DEBUG` output.
5. `adb_ui_tree` — the numbered list has text, resource id, content description and
   `center=(x, y)`. Tap that center with `adb_interact`/`adb tap`, then read the tree again.
6. `adb_screenshot` when the user should see the result, or to check layout and clipping. On MCP
   the image comes back with the path; on the command line open the printed file.

Use `adb_app_data` only on debug builds. `run-as` refuses release builds, which is expected; do
not try to work around it.

## Safety

Wireless debugging gives a computer broad control of the phone. Only pair with a device the user
owns, keep the pairing code private, and use the **Turn off Developer options** action on the ADB
screen when testing is finished on a localhost connection. Never leave a test phone paired to an
unknown computer.
