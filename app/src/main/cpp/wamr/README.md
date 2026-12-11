# Vendored WAMR subset (Train A slice 7)

Minimal vendored subset of [WebAssembly Micro Runtime](https://github.com/bytecodealliance/wasm-micro-runtime)
**2.4.6 @ `0fa421193212b3fb45c7f59ec53662cc2851fcc7`** (see `VERSION`),
Apache-2.0 WITH LLVM-exception (see `LICENSE` in this directory).

## What is vendored and why

The dependency closure actually referenced by
`build-scripts/runtime_lib.cmake` under our fixed option set
(interpreter + fast interpreter, everything else off):

| Path | Why |
|---|---|
| `build-scripts/{runtime_lib,config_common,version,package}.cmake` | Runtime source-list assembly + option handling |
| `core/config.h`, `core/version.h(.in)`, `core/deps/` | Build configuration + version macros |
| `core/iwasm/include/` | Public embedding API (`wasm_export.h`) |
| `core/iwasm/common/` | Runtime common (load/instantiate/exec-env, opcode helpers) |
| `core/iwasm/aot/aot_runtime.h`, `core/iwasm/compilation/aot.h` | Header-only deps pulled in by common sources even with AOT off (found by the slice-7 CI build failure + compile sweep; see `tmp/plan/wamr-closure-fix.md`) |
| `core/iwasm/interpreter/` | Classic + fast interpreter, loader |
| `core/shared/` (whole) | Platform (android/posix/common), mem-alloc, utils — selected by `shared_platform.cmake` |

Deliberately **excluded**: AOT/LLVM compilation (`core/iwasm/aot`,
`core/iwasm/compilation`, `wamr-compiler`), fast-JIT (`core/iwasm/fast-jit`),
all optional libraries (`libraries/libc-wasi`, `libc-uvwasi`, `libc-builtin`,
`lib-pthread`, `lib-wasi-threads`, `wasi-nn`, `debug-engine`, `libc-emcc`,
`lib-rats`, `thread-mgr`, `shared-heap`, `simde`), GC (`common/gc` cmake
hook stays uninvoked with `WAMR_BUILD_GC=0`), samples, tests, tooling.
Our `../CMakeLists.txt` sets the option set; do not enable excluded
features without re-deriving this closure.

## Updating the pin

1. Pick the new upstream commit; record it in `VERSION`.
2. Re-derive the closure: read `build-scripts/runtime_lib.cmake` at that
   commit, note every `include(...)` reachable under the option set in
   `../CMakeLists.txt`, and copy exactly those trees
   (`git archive <sha> <paths> | tar -x` into this directory works).
3. Re-check `core/iwasm/include/wasm_export.h` for API changes against
   `../wasm_jni.cpp` (instance creation, termination, native registration,
   instruction metering).
4. Re-run the device gate (`WasmDeviceTest`, API 26/30/34): it is the only
   proof the swap compiles, links (16 KB alignment), and runs.
5. Watch upstream security fixes between pins (see `SECURITY.md` upstream);
   a version bump here is a deliberate, reviewed change — never a floating
   fetch. `FetchContent` at configure time was considered and rejected:
   builds must be reproducible offline from the repo alone
   (CI has no GitHub fetch step for the app build today).

## Alignment (16 KB pages)

`ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` (passed from
`app/build.gradle.kts`) makes the NDK 27 toolchain link 64-bit ABIs with
`-Wl,-z,max-page-size=16384` (LOAD segments at 0x4000). Verified in
spike run 48709252567 (zero size overhead) and re-proven by every CI
release build + Test Lab run (alignment failures surface as install
failures on 16 KB devices). Do not bump the NDK without re-checking.
