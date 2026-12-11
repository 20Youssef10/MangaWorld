# manonga WASM guest — build provenance

Rust `no_std` guest implementing the manonga canary logic of
`../source.js` (v11, bridge API v1) under the frozen WASM guest ABI
(`tmp/plan/wasm-contract-freeze.md` §1): exports `memory` / `mw_alloc` /
`mw_invoke`, imports only `mw.*` (`mw_fetch`, `mw_parse`, `mw_select_text`,
`mw_select_attr`, `mw_resolve_url`, `mw_log`). The host does all HTML
parsing; the guest only orchestrates strings/arrays and hand-writes JSON.

Layout (split move-only for the CI 900-line new-file gate; this tree is
the canonical provenance — the binary under test is
`app/src/test/resources/wasm/manonga/source.wasm`):

- `lib.rs` — crate ABI: `mw_*` import declarations, the bump arena and
  `mw_alloc`, `mw_invoke` dispatch.
- `json.rs` — JSON writer/reader helpers and arena string lists.
- `ctx.rs` — entry-call ctx JSON parsing (freeze §1.5).
- `host.rs` — `mw_*` import wrappers.
- `helpers.rs` — shared JS-logic helpers (segments, first-number, genre table).
- `entries.rs` — list-like entries: home, browse, search, pages, genres.
- `detail.rs` — detail entry and its h3/title helpers.
- `Cargo.toml` — `cdylib`, release profile `panic = "abort"`,
  `opt-level = 2`, LTO, `codegen-units = 1`, `strip = true`,
  `incremental = false` (the spike/slice-1 guest settings).
- `rust-toolchain.toml` — pins `1.100.0` + `wasm32-unknown-unknown`
  (rustc 1.100.0 `0ef1bc386 2026-11-09`, the spike/slice-1 version).
  `Cargo.lock` is committed with the project (zero dependencies).

## Build

```bash
cd dashboard/plugins/_incoming/manonga/src
rustup target add --toolchain 1.100.0 wasm32-unknown-unknown   # once
cargo build --release --target wasm32-unknown-unknown --locked
# -> target/wasm32-unknown-unknown/release/manonga_wasm_guest.wasm
cp target/wasm32-unknown-unknown/release/manonga_wasm_guest.wasm ../v12/source.wasm
```

No other inputs: no build script, no network at build time (zero
dependencies; `--locked` + `--offline` also works once the toolchain
target is installed). `target/` is gitignored (`src/.gitignore`).

`wasm-opt` is **not** used: it is not part of the documented toolchain,
and it is unnecessary — the stripped LTO output is 45,571 bytes
(8.7 % of the 512 KiB `WASM_MAX_BYTES` cap), so an optimiser pass would
only add provenance/build variance for no gate-relevant gain. Chicory
interprets the module; there are no SIMD/bulk-memory features to rewrite.

## Verified shape of the built module (this build)

- Size: **45,571 bytes** (≤ 512 KiB cap, freeze Q1).
- Exports: `memory`, `mw_alloc (i32)->i32`, `mw_invoke (i32,i32,i32)->i64`.
- Imports: exactly six, all module `mw` — `mw_fetch` (8×i32→i64),
  `mw_parse` (4×i32→i32), `mw_select_text` (3×i32→i64),
  `mw_select_attr` (5×i32→i64), `mw_resolve_url` (3×i32→i64),
  `mw_log` (4×i32→i32). No WASI, nothing else.
- Memory: 273 initial pages (16 MiB bump arena + stack/data), below the
  freeze Q15 ceiling (2,048 pages); the runner always passes the cap
  explicitly regardless.

See `tmp/plan/manonga-wasm-port-report.md` for the parity results and the
recorded sha256 of the staged v12 candidate.
