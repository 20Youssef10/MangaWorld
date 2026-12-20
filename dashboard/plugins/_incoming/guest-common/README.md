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

## Spike scope

asq3 only. No manifest, pin, staging or floor-asset changes. The other
six Madara crates are untouched and keep their inline copies until a
Phase 1 wave.
