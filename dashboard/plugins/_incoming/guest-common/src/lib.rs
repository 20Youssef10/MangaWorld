//! guest-common — shared guest infrastructure for the Rust WASM guests
//! under `dashboard/plugins/_incoming/` (Phase 0b spike, plan:
//! `tmp/review/guest-shared-crate-plan.md` §2.3a/§3 Phase 0b).
//!
//! Plain rlib (no cdylib, no_std, zero deps) consumed via PATH dependency
//! by guests that keep their own crate root, toolchain pin and
//! `[profile.release]` — explicitly NOT a Cargo workspace. The final
//! cdylib's panic handler, `mw_alloc` export and `mw_invoke` dispatch
//! stay in the guest crate; this crate supplies the arena, the frozen
//! `mw_*` extern block and the JSON/host helper supersets.

#![no_std]

pub mod arena;
pub mod ctx;
pub mod dates;
pub mod helpers;
pub mod host;
pub mod json;
pub mod jsonx;
