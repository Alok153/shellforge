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

## Local Models engines (offline coding runtime)

ShellForge v2.8 adds an optional, isolated (`:local_llm`) offline coding runtime with three
engines behind one interface, and v2.9 expands it with OpenCL GPU acceleration, MoE disk
streaming, prompt KV cache reuse and shared `AKN ForgeFactory` model storage. All bundled native
libraries are ARM64 Android builds with 16 KB (`0x4000`) ELF LOAD segment alignment. ShellForge
does not bundle any model weights: the curated models in Settings → Local Models are downloaded on
demand from Hugging Face under each model's own license (for example Apache-2.0 for
Qwen2.5-Coder and the Gemma Terms of Use for Gemma), and imported models remain the user's own
files.

| Component | License | Bundled artifacts | Source |
| --- | --- | --- | --- |
| [llama.cpp](https://github.com/ggml-org/llama.cpp) | MIT | `libllama.so` (ARM64, CPU backend with ARMv8.2 dotprod/i8mm/KleidiAI plus OpenCL backend with Adreno kernels and embedded OpenCL kernels, built with `GGML_OPENCL=ON -DGGML_OPENCL_USE_ADRENO_KERNELS=ON`) | [ggml-org/llama.cpp](https://github.com/ggml-org/llama.cpp) |
| [Khronos OpenCL-Headers](https://github.com/KhronosGroup/OpenCL-Headers) | Apache-2.0 | OpenCL C headers used to compile the llama.cpp OpenCL backend (statically compiled into `libllama.so`) | [KhronosGroup/OpenCL-Headers](https://github.com/KhronosGroup/OpenCL-Headers) |
| [Khronos OpenCL ICD Loader](https://github.com/KhronosGroup/OpenCL-ICD-Loader) | Apache-2.0 | ICD loader statically linked into `libllama.so`, configured to probe Android vendor ICD manifests and `libOpenCL_adreno.so` with CPU fallback when no OpenCL runtime exists | [KhronosGroup/OpenCL-ICD-Loader](https://github.com/KhronosGroup/OpenCL-ICD-Loader) |
| [Google AI Edge LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) | Apache-2.0 | `com.google.ai.edge.litertlm:litertlm-android:0.11.0` Maven artifact, including its `liblitertlm_jni.so` | [google-ai-edge/LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) |
| [Alibaba MNN](https://github.com/alibaba/MNN) | Apache-2.0 | `libMNN.so`, `libllm.so`, `libMNN_CL.so`, `libMNNOpenCV.so`, `libMNN_Express.so`, `libMNN_Vulkan.so`, `libMNNAudio.so` (ARM64, MNN-LLM runtime) | [alibaba/MNN](https://github.com/alibaba/MNN) |
| Android NDK `libc++_shared.so` | Apache-2.0 with LLVM Exception | `libc++_shared.so` (C++ runtime used by the bundled native engines) | [Android NDK](https://developer.android.com/ndk) |

The JNI bridges `libshellforge_llama_jni.so`, `libshellforge_mnn_jni.so` and their Kotlin
counterparts in `com.termfold.app.llm.nativebridge` are ShellForge's own code and are licensed
under the same Apache License 2.0 as the rest of ShellForge. They use the public C APIs of the
libraries above. Upstream engine libraries are built from their public sources with ShellForge's
build configuration (for llama.cpp: ARMv8.2 CPU and OpenCL backends plus the statically linked
Khronos ICD loader patched to search Android vendor paths); any build-time patches remain under
the upstream MIT/Apache-2.0 licenses above.

The loopback OpenAI-compatible server (`127.0.0.1:11435/v1`) is ShellForge code and relies only on
the JDK/Android networking classes. The "Use Local Model" wiring writes guest-side configuration
files for OpenCode, Pi and Free-Pi, but those tools are not bundled with ShellForge and remain
under their own licenses and terms.
