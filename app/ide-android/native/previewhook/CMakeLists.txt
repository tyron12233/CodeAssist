# libpreviewhook.so: LSPlant (ART method hooking) + Dobby (inline hooks) + xDL (libart symbol lookup), linked into one
# self-contained library with a static libc++ (ANDROID_STL=none + LSPosed's libcxx prefab, as lsplant-standalone does).
# Built by build.sh inside an LSPlant checkout (LSPLANT_DIR); the result is committed as a prebuilt under jniLibs.
cmake_minimum_required(VERSION 3.28)
project(previewhook)

set(CMAKE_CXX_STANDARD 23)
# LSPosed's libcxx prefab is the minimal runtime (no RTTI, no exceptions); everything linked against it, LSPlant and
# dex_builder included, has to be compiled the same way (LSPlant's cmaker plugin adds these flags in its own build).
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -fno-exceptions -fno-rtti")

find_package(cxx REQUIRED CONFIG)
find_package(dobby REQUIRED CONFIG)

set(LSPLANT_BUILD_SHARED OFF CACHE BOOL "" FORCE)
add_subdirectory(${LSPLANT_DIR}/lsplant/src/main/jni lsplant)

set(XDL ${LSPLANT_DIR}/test/src/main/jni)
add_library(previewhook SHARED
        previewhook.cpp
        ${XDL}/xdl.c
        ${XDL}/external/xDL/xdl/src/main/cpp/xdl_iterate.c
        ${XDL}/external/xDL/xdl/src/main/cpp/xdl_linker.c
        ${XDL}/external/xDL/xdl/src/main/cpp/xdl_lzma.c
        ${XDL}/external/xDL/xdl/src/main/cpp/xdl_util.c)
target_include_directories(previewhook PRIVATE ${XDL} ${LSPLANT_DIR}/lsplant/src/main/jni/include)
target_link_libraries(previewhook PRIVATE lsplant_static dobby::dobby cxx::cxx log)
target_compile_options(previewhook PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections)
# 16 KB pages (Android 15+ devices, the API 37 ps16k emulator) need 16 KB-aligned segments.
target_link_options(previewhook PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 -s)
