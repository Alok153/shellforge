# Host-clang fallback for producing the ARM64 sandbox runtime.
#
# The NDK installed in this build environment is the Android-host variant: its clang is an
# /system/bin/linker64 executable and cannot run inside the Debian/PRoot guest. This toolchain
# keeps the NDK's sysroot, headers, CRT objects and prefab libraries, but drives them with the
# host's native clang and lld. It is only selected when local.properties sets
# `shellforge.hostClangFallback=true`; a normal developer machine uses the NDK toolchain unchanged.
#
# The library is compiled without libc++ on purpose: the runtime uses only C/POSIX APIs, so the
# result depends on libc, liblog, libdl, libm and libbytehook, nothing else.

# Linux, not Android: CMake's Android platform module would replace these compilers with the
# NDK's (unrunnable) ones. The clang --target triple below is what makes the output Android ELF.
set(CMAKE_SYSTEM_NAME Linux CACHE STRING "Linux" FORCE)
set(CMAKE_SYSTEM_VERSION 1)

if(NOT ANDROID_NDK AND DEFINED CMAKE_ANDROID_NDK)
    set(ANDROID_NDK "${CMAKE_ANDROID_NDK}")
endif()
if(NOT ANDROID_NDK AND DEFINED ENV{ANDROID_NDK_HOME})
    set(ANDROID_NDK "$ENV{ANDROID_NDK_HOME}")
endif()
if(NOT ANDROID_NDK AND DEFINED ENV{ANDROID_NDK_ROOT})
    set(ANDROID_NDK "$ENV{ANDROID_NDK_ROOT}")
endif()
if(NOT ANDROID_NDK)
    # try_compile re-includes this file in a child project without AGP's -DANDROID_NDK. The
    # checkout's own local.properties names the same NDK that Gradle used.
    set(_shellforge_local "${CMAKE_CURRENT_LIST_DIR}/../../../../local.properties")
    if(EXISTS "${_shellforge_local}")
        file(STRINGS "${_shellforge_local}" _ndk_line REGEX "^ndk[.]dir=")
        if(_ndk_line)
            string(REGEX REPLACE "^ndk[.]dir=" "" ANDROID_NDK "${_ndk_line}")
        endif()
    endif()
endif()
if(NOT ANDROID_NDK)
    message(FATAL_ERROR "host-clang fallback needs -DANDROID_NDK=<ndk path>")
endif()
set(ANDROID_NDK "${ANDROID_NDK}" CACHE PATH "Android NDK used for sysroot and prefab" FORCE)

set(NDK_SYSROOT "${ANDROID_NDK}/toolchains/llvm/prebuilt/linux-x86_64/sysroot")
if(NOT EXISTS "${NDK_SYSROOT}/usr/include/jni.h")
    message(FATAL_ERROR "host-clang fallback: ${NDK_SYSROOT} is not an NDK sysroot")
endif()

set(CMAKE_C_COMPILER /usr/bin/clang)
set(CMAKE_CXX_COMPILER /usr/bin/clang++)
set(CMAKE_C_COMPILER_TARGET aarch64-linux-android26)
set(CMAKE_CXX_COMPILER_TARGET aarch64-linux-android26)
set(CMAKE_SYSROOT "${NDK_SYSROOT}")
# Prefab installs its CMake configs under lib/<android triple>/cmake/<package>.
set(CMAKE_LIBRARY_ARCHITECTURE aarch64-linux-android)
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)

set(CMAKE_C_FLAGS_INIT "-fPIC")
set(CMAKE_CXX_FLAGS_INIT "-fPIC -fno-exceptions -fno-rtti -fno-threadsafe-statics -nostdinc++")
# -nostdlib keeps the host's glibc out of the link; CMakeLists.txt names the Android libraries.
set(CMAKE_EXE_LINKER_FLAGS_INIT "-nostdlib -fuse-ld=lld -L${NDK_SYSROOT}/usr/lib/aarch64-linux-android/26")
set(CMAKE_SHARED_LINKER_FLAGS_INIT "-nostdlib -fuse-ld=lld -L${NDK_SYSROOT}/usr/lib/aarch64-linux-android/26")

set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
