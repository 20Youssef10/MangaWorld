# guest-common (Phase 0b spike)

Shared guest infrastructure for the Rust WASM guests, consumed by **path
dependency** — explicitly not a Cargo workspace (plan:
`tmp/review/guest-shared-crate-plan.md` §2.3a/§3). Each guest keeps its
own crate root under `_incoming/<id>/src/`, its own `rust-toolchain.toml`
pin and its own `[profile.release]`; this crate is a plain `#![no_std]`
rlib with zero dependencies. The empty `[workspace]` table in
`Cargo.toml` is a guard so a future workspace at `_incoming/` cannot
silently absorb it (and move guests' `target/` dirs).

Placement: `_incoming/guest-common/` per the plan. The guest-build
workflow iterates an explicit `GUEST_IDS` list (this crate is not in it),
and the batch signer skips directories without `plugin.json`, so neither
mistakes this crate for a guest. No workflow change was needed for the
spike; the `--locked` build needs the adopter's `Cargo.lock` to gain the
checksum-free `guest-common` path entry (hand-derived in asq3's lock).

## Contents

- `arena` — the 16 MiB bump arena + memory helpers, moved verbatim from
  the Madara guest `lib.rs`. The guest crate keeps the `#[no_mangle]`
  `mw_alloc` export, delegating to `arena::host_alloc`.
- `host` — the frozen `mw_*` extern block (all 7 imports, module `mw`)
  plus wrapper superset (below).
- `json` — JSON reader/writer superset (below).

## Superset decisions (asq3 spike audit)

Every function that differs across guest lines was audited against
asq3's actual call sites. Rule for the spike: **behaviour-identical for
asq3** — a superset variant that changes observable behaviour on inputs
asq3 feeds it is deferred, however attractive.

Adopted (additive; zero asq3 call sites — grep-verified):

- `Writer::num_token`, `Writer::num_i64`, `Writer::num_f64` (azora-line
  Block A; bodies verbatim from azora's `json.rs`).
- `StrList::set` (azora-line; used by azora/mangasid insertion sorts).
- `StrList::is_empty` — already present in the Madara base.
- Host aliases: `fetch_get_headers`, `fetch_opt`, `fetch_opt_h`,
  `fetch_opt_headers`, `fetch_post_opt` (mangasid's name for the same
  non-trapping POST), `json_headers` (mesh/procomic helper).

Kept as the asq3 variant (superset variant changes trap boundaries):

- `StrList::push` — **trap on overflow** (Madara base), not the
  azora-line grow-on-overflow. Reachable divergence: unguarded pushes
  exist in asq3 (`chapters.rs` `extract_inner_text` into a 16-cap list,
  `ctx.rs` config keys into a 64-cap list); a >cap input traps today
  and would succeed under grow. (Plan §1.3 missed this divergence —
  it is not a comment-only difference.)
- `parse_string_array` — fixed 1,000-item header (Madara base), not
  the MangaReader exact-count pre-pass. Callers are only the host
  `mw_select_*` wrappers; the host caps results at 1,000
  (`ScriptContract.MAX_SELECT_RESULTS`, enforced in `WasmBridge`), so
  contents are identical, but the arena footprint differs per select
  and the exhaustion-trap boundary moves on fragment-heavy pages.
  Adopting exact-count is a deliberate Phase 2 behaviour decision.

Host core = the Madara variant verbatim, including the blank-body
`parse_doc` guard (whitespace-only → `"<html></html>"`), which asq3's
call sites already depend on.


## Phase 2 addendum (MangaReader family: hijala/lavascans/stellarsaber)

- `ctx` is now the union: the generic bounded `cfg_keys`/`cfg_vals` +
  `cfg_get` (Madara semantics, first-wins) plus the MangaReader typed
  fields `cfg_list_path`/`cfg_ownership_prefix`/`cfg_stellar_flavour`
  with `list_path()`/`ownership_enabled()`/`stellar_flavour()`/
  `source_prefix()`. Typed population in `parse_config_object` is
  unbounded + last-wins (the MangaReader parser's semantics),
  independent of the generic-list bounds; absent keys leave all fields
  at None. Madara guests were not rebuilt for this change (their pin
  `38570a8f…` serves untouched); on a future Madara rebuild the typed
  fields are written-but-unread and DCE-eligible.
- `json::parse_string_array_exact` added as a distinct function (the
  MangaReader exact-count variant). The fixed-1,000
  `parse_string_array` is unchanged for Madara. Contents are identical
  for every host-reachable input (host caps selects at 1,000,
  `ScriptContract.MAX_SELECT_RESULTS`); the variants differ only in
  per-select arena footprint — which is load-bearing for the
  MangaReader fragment extraction (~15 selects × ~79 fragments ×
  16 KiB fixed header > 16 MiB arena), so the families keep their own.
- MangaReader `host` is NOT adopted wholesale: it stays guest-local as
  a thin module (fetch wrappers re-exported from here; `parse_doc` +
  `select_*` local). Evidence: a whitespace-only 200 body traps today
  at every probing MangaReader call site (the bridge refuses blank
  `mw_parse` input), whereas this crate's Madara `parse_doc` substitutes
  an empty document — adopting it would change trap→empty/fallback
  outcomes in detail/browse/search/home/genres/pages. The empty-body
  guard (both variants substitute a stub) is preserved either way.
- `helpers` module = the MangaReader `helpers.rs` (byte-identical
  across hijala/lavascans/stellarsaber; only visibility + arena paths
  adjusted). Madara guests keep their local `helpers.rs` variant until
  a Phase 3 identical-core extraction.

## Spike scope

Historical (spike + Phase 1): asq3 only, then the Madara family. Phase 2
above extends adoption to the MangaReader three (which keep a local
thin `host`).

## Phase 3 addendum (custom guests: olympus/areascans/starz/azora/mangasid/meshmanga/procomic/manonga)

- `json::GrowStrList` + `json::parse_string_array_grow` added as DISTINCT
  types/functions (azora-line grow-on-overflow `push`, body verbatim from
  azora's json.rs; `set` keeps the common trap-on-out-of-cap semantics —
  verified identical in the azora line). starz/azora/mangasid keep a
  guest-local `json` shim aliasing `StrList = GrowStrList` so their
  fixed-cap lists (16-entry alt-titles, 8/16-entry genre lists) keep
  grow-on-overflow outcomes; every other guest uses the common trap
  `StrList` unchanged. `parse_string_array` (fixed-1,000) is unchanged
  for trap guests; the grow parser differs only in the list type.
- `ctx` gains two azora/mangasid-line accessors as DISTINCT methods:
  `query()` (field-dot accessor) and `page_int()` (no positivity guard —
  page 0/negative pass through; only absent collapses to 1), distinct
  from `page_i64()` (Madara-line, <=0 collapses to 1). All eight custom
  manifests carry empty `config`, so the union `config` parsing stays
  dormant for them (WasmScraper threads `config` only when non-empty);
  the parsed status/type/sort fields map 1:1 where the guest ctx had
  them and are dormant extras for manonga (which had none).
- New `jsonx` module: the meshmanga/procomic pair was byte-identical;
  moved verbatim (only `crate::str_of` -> `crate::arena::str_of`).
- New `dates` module: the azora/mangasid pair was code-identical
  (trailing blank line only); moved verbatim from azora's file.
  starz's dates variant (strict Arabic-date parse) stays guest-local.
- No custom guest adopts this crate's `host::parse_doc`: every custom
  line's `parse_doc` has NO blank-body guard (blank/whitespace bodies
  reach `mw_parse` and trap there today), so each keeps a thin local
  host (fetch wrappers re-exported from here; `parse_doc`/`select_*`
  local with the guest's `parse_string_array` variant) — the hijala
  Phase 2 pattern. Adopting the Madara whitespace guard would flip
  trap outcomes to empty documents at probing call sites.
- Helpers: olympus/areascans/starz share a 21–22-fn body-identical core
  with `helpers` here (plus `float_id_str`, and `absolute_url_base` for
  areascans — path-only differences); those fns now re-export from here
  and the guest-local variants (`fix_cover` without percent-decoding;
  starz's `absolute_url_base` http-upgrade variant and its GrowStrList-
  typed `preferred_at`) stay local. azora/mangasid/meshmanga/procomic/
  manonga helpers have no body-identical core with `helpers` here (all
  overlapping bodies differ) and stay guest-local whole. `frag`/`wire`/
  `items` stay guest-local: frag returns the grow `StrList` and uses the
  azora-line `byte_find`; wire depends on guest-local frag + helpers
  variants; items differs semantically (azora `fix_cover(base, cover)`
  + base param vs mangasid raw cover).
- Import surface: meshmanga (2 imports), procomic (5), manonga (6)
  previously declared subsets of the `mw_*` externs; guest-common
  declares all 7. Unused imports are DCE-eligible and the host check is
  an allow-list superset (`WasmContract.ALLOWED_IMPORTS`), so either
  outcome loads (plan §2.3a/§4).
