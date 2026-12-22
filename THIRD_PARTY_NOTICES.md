# Third-party notices

ShellForge is licensed under the Apache License 2.0 (see [LICENSE](LICENSE)). The app, its APK and
this repository also contain the following third-party components, each under its own license.
Where a license requires the corresponding source to be available, it is linked below.

## Upstream: TermFold

ShellForge is an independent, modified build derived from
[TermFold](https://github.com/Bibarud/TermFold) by **Bibarud** and TermFold contributors, used under
the Apache License 2.0. The original copyright notices and license are preserved. ShellForge's
changes include the application identity (`com.akn.shellforge`), the NVIDIA NIM Free AI Hub, dynamic
versioning, the launcher mark and an experimental APK sandbox. ShellForge is not affiliated with or
endorsed by the TermFold project.

## Experimental APK sandbox: NEXTVM and ByteHook

The two-process sandbox design is inspired by
[NEXTVM](https://github.com/TanvirHossain2/NEXTVM) by **Tanvir Hossain** and contributors, licensed
under the Apache License 2.0. ShellForge's runtime is its own implementation: the Java/Kotlin
stage (`SandboxVirtualization.kt`) and the ARM64 native library in `app/src/main/cpp/` are written
for this project. **No NEXTVM source code or native library is bundled.**

The native I/O redirects use [ByteHook](https://github.com/bytedance/bhook) by ByteDance, which is
delivered as the `com.bytedance:bytehook` Maven artifact and its ShadowHook dependency. Both are
MIT-licensed and are bundled in the APK as `libbytehook.so` and `libshadowhook.so`.

The slot process installs hidden-API exemptions with
[LSPosed HiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) 6.2
(`org.lsposed.hiddenapibypass:hiddenapibypass`), Copyright (C) 2021-2025 LSPosed, licensed under the
Apache License 2.0. The library is used unmodified and only inside `:sandbox_p0` / `:sandbox_p1`.

## Bundled executables (`app/src/main/jniLibs/`)

| Component | Version | License | Source |
| --- | --- | --- | --- |
| PRoot (Termux build): `libproot.so`, `libproot-loader.so` | 5.1.107.92 | GPL-2.0 | [termux/proot](https://github.com/termux/proot), packaging in [termux/termux-packages](https://github.com/termux/termux-packages/tree/master/packages/proot) |
| talloc: `libtalloc.so` | 2.4.3 | LGPL-3.0-or-later | [samba.org/ftp/talloc](https://www.samba.org/ftp/talloc/), packaging in [termux/termux-packages](https://github.com/termux/termux-packages/tree/master/packages/libtalloc) |
| libandroid-shmem: `libandroid-shmem.so` | 0.7 | BSD-3-Clause | [termux/libandroid-shmem](https://github.com/termux/libandroid-shmem) |
| VirGL server and renderer: `libvirglserver.so`, `libvirglrenderer.so` (ARM64) | 1.3.0 | MIT (licenses in `assets/licenses/virglrenderer/`) | [termux-packages virglrenderer](https://github.com/termux/termux-packages/tree/master/packages/virglrenderer), [virglrenderer](https://gitlab.freedesktop.org/virgl/virglrenderer) |

These are the unmodified Termux builds, taken from the packages at
`https://packages.termux.dev/apt/termux-main/pool/main` by `tools/fetch-shell-runtime.py`. The only
change is that `libproot.so`'s `DT_NEEDED` entry for `libtalloc.so.2` is rewritten in place to
`libtalloc.so` so Android installs it (see the script). ShellForge runs PRoot as a separate program;
it does not link against it. The corresponding source is available at the links above.

## Bundled data (`app/src/main/assets/`)

| Component | License | Source |
| --- | --- | --- |
| Debian 13 "trixie-slim" base image (`debian-*.bin`) | Various free licenses (see `/usr/share/doc/*/copyright` inside the image) | [debuerreotype/docker-debian-artifacts](https://github.com/debuerreotype/docker-debian-artifacts); package sources at [sources.debian.org](https://sources.debian.org) |
| Mozilla CA certificate bundle (`ca-certificates.crt`) | MPL-2.0 | Ubuntu's [`ca-certificates`](https://launchpad.net/ubuntu/+source/ca-certificates) package |
| CodeMirror 6 and its language packages (`editor/editor.js`, built from `tools/editor/`) | MIT | [codemirror.net](https://codemirror.net) |
| Material Icon Theme file and folder icons (`fileicons/`) | MIT (`fileicons/LICENSE`) | [material-extensions/vscode-material-icon-theme](https://github.com/material-extensions/vscode-material-icon-theme) |
| Terminal font: JetBrains Mono (`font/`) | SIL Open Font License 1.1 | [JetBrains Mono](https://www.jetbrains.com/lp/mono/) |
| UI font: Outfit (`font/`) | SIL Open Font License 1.1 | [Outfit](https://fonts.google.com/specimen/Outfit) |

Debian is a registered trademark of Software in the Public Interest, Inc., and Ubuntu of Canonical
Ltd. ShellForge is not affiliated with or endorsed by either.

## Libraries

| Library | License |
| --- | --- |
| Termux `terminal-emulator` and `terminal-view` 0.118.3 | Apache-2.0 |
| ByteHook 1.1.1 (`libbytehook.so`) | MIT |
| ShadowHook 1.1.1 (`libshadowhook.so`) | MIT |
| LSPosed HiddenApiBypass 6.2 | Apache-2.0 |
| AndroidX, Jetpack Compose, Kotlin, kotlinx.coroutines | Apache-2.0 |
| Coil (image loading, SVG) | Apache-2.0 |
| Apache Commons Compress | Apache-2.0 |

## AI providers and model catalogs

The Free AI Hub reads public model lists from OpenRouter and NVIDIA NIM and can launch third-party
CLI agents (OpenCode, Pi and others) that you install yourself. Model names, prices and availability
belong to their providers and can change at any time. NVIDIA NIM requires a user-supplied
`NVIDIA_API_KEY`; ShellForge bundles no model weights or provider credentials. NVIDIA, NIM,
OpenRouter, OpenCode, Pi and all other product names are trademarks of their respective owners.
ShellForge is not affiliated with or endorsed by any of them.

## Agents

ShellForge does not bundle any AI agent. Agents (Claude Code, Codex, Gemini CLI, OpenCode, Cursor,
Devin, Pi, omp, Google Antigravity and others) are downloaded from their official sources when you
first use them, under their own licenses and terms. All product names are trademarks of their
respective owners; ShellForge is not affiliated with any of them.
