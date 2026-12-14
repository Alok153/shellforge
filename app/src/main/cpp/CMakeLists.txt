cmake_minimum_required(VERSION 3.22.1)

project(shellforge_sandbox LANGUAGES CXX)

# ByteHook is delivered as a prefab module by com.bytedance:bytehook. The prefab package
# contains bytehook.h and the per-ABI libbytehook.so that this runtime links against.
find_package(bytehook REQUIRED CONFIG)

add_library(shellforge_sandbox SHARED shellforge_sandbox.cpp)

target_compile_features(shellforge_sandbox PRIVATE cxx_std_17)
target_compile_options(shellforge_sandbox PRIVATE -Wall -Wextra -Wno-unused-parameter)
target_link_options(shellforge_sandbox PRIVATE -Wl,-z,max-page-size=16384)

target_link_libraries(shellforge_sandbox PRIVATE
    bytehook::bytehook
    android
    log
    dl
    m
    c
)
