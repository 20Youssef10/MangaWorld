//! mangasid (mangasid.com) — WASM guest port of the `MangaSidScraper`
//! builtin (app/src/main/kotlin/.../scraper/MangaSidScraper.kt).
//!
//! Guest ABI per `tmp/plan/wasm-contract-freeze.md` §1 (the contract
//! `core/source/wasm/WasmRunner.kt` enforces): exports `memory`,
//! `mw_alloc(len:i32)->i32`, `mw_invoke(entry:i32, ptr:i32, len:i32)->i64`
//! packed FREEZE order (bits 0..31 = ptr, bits 32..63 = len) pointing at a
//! UTF-8 JSON result document; imports only module `mw` (§1.3).
//!
//! The builtin is an Astro-island scraper: the detail page carries every
//! chapter inside `<astro-island props="…">` (MangaChaptersLoader) in
//! the Astro wire format. Exactly as the builtin does, that extraction and
//! the wire decode happen guest-side on the raw fetched bytes (wire.rs) —
//! never through the host DOM, whose 64 KiB select-item cap would truncate
//! the ~99 KB live props payload (measured 2026-12-11). Everything else
//! (list cards, meta rows, chapter pages, genres) is ordinary HTML and
//! stays host-side via `mw_parse`/`mw_select_*`; per-card fields use the
//! host-returned `.manga-card` fragments (cards.rs) because the select
//! surface has no per-element scoping.
//!
//! Entry ids (freeze §1.2): 0=home, 1=detail, 2=pages, 3=search,
//! 4=browse, 5=genres — the entries MangaSidScraper implements
//! (getPopularManga has no WASM entry: WasmScraper projects
//! home.featured, a frozen-ABI shape — see README).
//!
//! One instance serves exactly one call (freeze §1.1): the bump arena is
//! never reset or freed inside `mw_invoke`.
//!
#![no_std]

mod cards;
mod chapters;
mod detail;
mod entries;
mod frag;
mod helpers;
mod host;
mod items;
mod json;
mod sha256;
mod wire;

pub(crate) use guest_common::arena::{
    arena_alloc, arena_concat, arena_copy, slice_static, str_of, trap,
};
pub(crate) use guest_common::ctx;
pub(crate) use guest_common::dates;

use core::panic::PanicInfo;

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    loop {}
}

// The bump arena, the frozen `mw_*` extern block and the JSON/ctx helpers
// now live in the shared `guest-common` crate (Phase 3:
// _incoming/guest-common/, consumed by path dependency and re-exported
// above so every other module keeps its `crate::...` paths). `json` stays guest-local as a thin shim over the grow-line list type (see json.rs).
// `host` stays guest-local (thin module): its parse_doc/select semantics
// are pinned to the mangasid line (see host.rs). The guest crate keeps only
// its exports: the panic handler and `mw_alloc` below delegate to
// `guest_common::arena::host_alloc`. The arena is still never reset
// inside an invoke (see the module docs above).

#[no_mangle]
pub extern "C" fn mw_alloc(size: i32) -> i32 {
    guest_common::arena::host_alloc(size)
}

#[no_mangle]
pub extern "C" fn mw_invoke(entry_id: i32, ptr: i32, len: i32) -> i64 {
    let ctx_bytes: &'static [u8] = slice_static(ptr, len);
    let ctx = ctx::parse_ctx(ctx_bytes);
    match entry_id {
        0 => entries::entry_home(&ctx),
        1 => detail::entry_detail(&ctx),
        2 => entries::entry_pages(&ctx),
        3 => entries::entry_search(&ctx),
        4 => entries::entry_browse(&ctx),
        5 => entries::entry_genres(&ctx),
        _ => trap(), // freeze §1.2: out-of-range ids trap, never guess
    }
}
