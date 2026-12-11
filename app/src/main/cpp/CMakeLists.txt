# Train A slice 7: WAMR execution backend (see wamr/README.md for the
# vendored subset, pin, and update procedure).
#
# One shared library, `libmangaworld_wasm.so`, containing:
#   - WAMR runtime (interpreter + fast interpreter only; AOT/JIT/FAST_JIT/
#     LAZY_JIT/WASI/GC/multimodule/pthread all OFF — the guest ABI is
#     core-module + our seven `mw_*` host imports and nothing else), and
#   - our JNI shim (wasm_jni.cpp) bridging guest calls to WasmBridgeSession.
#
# 16 KB page-size alignment (device gate, verified in WAMR spike run
# 48709252567): the NDK toolchain variable ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON
# is passed from app/build.gradle.kts externalNativeBuild arguments; it makes
# the toolchain link 64-bit ABIs with -Wl,-z,max-page-size=16384. Do not
# remove it without re-verifying LOAD alignment on every 64-bit ABI.

cmake_minimum_required(VERSION 3.22)

project(mangaworld_wasm CXX C ASM)

# --- WAMR target mapping from the Android ABI -------------------------------
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(WAMR_BUILD_TARGET "AARCH64")
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(WAMR_BUILD_TARGET "ARMV7")
elseif(ANDROID_ABI STREQUAL "x86")
    set(WAMR_BUILD_TARGET "X86_32")
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(WAMR_BUILD_TARGET "X86_64")
else()
    message(FATAL_ERROR "mangaworld_wasm: unsupported ANDROID_ABI '${ANDROID_ABI}'")
endif()

# --- WAMR build options (deliberately minimal, freeze §1.1/§7) --------------
set(WAMR_BUILD_PLATFORM "android")
set(WAMR_BUILD_INTERP 1)
set(WAMR_BUILD_FAST_INTERP 1)
set(WAMR_BUILD_AOT 0)
set(WAMR_BUILD_JIT 0)
set(WAMR_BUILD_FAST_JIT 0)
set(WAMR_BUILD_LAZY_JIT 0)
set(WAMR_BUILD_LIBC_BUILTIN 0)
set(WAMR_BUILD_LIBC_WASI 0)
set(WAMR_BUILD_LIBC_UVWASI 0)
set(WAMR_BUILD_MULTI_MODULE 0)
set(WAMR_BUILD_LIB_PTHREAD 0)
set(WAMR_BUILD_LIB_WASI_THREADS 0)
set(WAMR_BUILD_GC 0)
set(WAMR_BUILD_SIMD 0)
# Instruction metering backs the freeze Q2 fuel backstop (see WasmContract):
# without it wasm_runtime_set_instruction_count_limit is a no-op stub.
set(WAMR_BUILD_INSTRUCTION_METERING 1)

set(WAMR_ROOT_DIR ${CMAKE_CURRENT_SOURCE_DIR}/wamr)
include(${WAMR_ROOT_DIR}/build-scripts/runtime_lib.cmake)

add_library(mangaworld_wasm SHARED
    ${WAMR_RUNTIME_LIB_SOURCE}
    wasm_jni.cpp
)

target_include_directories(mangaworld_wasm PRIVATE
    ${WAMR_ROOT_DIR}/core/iwasm/include
    ${WAMR_ROOT_DIR}/core/iwasm/interpreter
)
target_link_libraries(mangaworld_wasm log)
