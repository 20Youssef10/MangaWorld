//! procomic.pro — WASM guest port of the Kotlin builtin `ProComicScraper`
//! (public JSON API with SSR-HTML fallbacks, engine API).
//!
//! Guest ABI per `tmp/plan/wasm-contract-freeze.md` §1 (the same contract
//! `core/source/wasm/WasmRunner.kt` enforces):
//!   exports: `memory`, `mw_alloc(len:i32)->i32` (0 on failure, non-zero for
//!            len 0), `mw_invoke(entry:i32, ptr:i32, len:i32)->i64` packed
//!            FREEZE order (bits 0..31 = ptr, bits 32..63 = len) pointing at
//!            a UTF-8 JSON result document.
//!   imports (module "mw", freeze §1.3): `mw_fetch`, `mw_parse`,
//!            `mw_select_text`, `mw_select_attr`, `mw_log` (no
//!            `mw_resolve_url`: `mw_select_attr` already absolutises URL
//!            attributes host-side). The host does ALL HTML parsing; this
//!            guest only orchestrates strings/arrays, decodes the JSON API
//!            hand-rolled (`jsonx.rs`) and builds result JSON by hand —
//!            `no_std`, core only, no allocator beyond the bump arena below.
//!
//! Entry ids (freeze §1.2): 0=home, 1=detail, 2=pages, 3=search, 4=browse,
//! 5=genres. The LOGIC is ported from `ProComicScraper.kt` entry-for-entry
//! (same `/api/public/series` routes, SSR-HTML fallbacks, field names and
//! skip/failure rules, incl. Turnstile detection ported guest-side as a
//! trap — the WebView solver itself stays host-side, see README.md).
//! Known adapter-level deviations: `getPopularManga` projects home
//! `featured` (the builtin fetches `sort=popular` separately), and
//! `getMangaByGenre` routes through browse (the builtin uses a dedicated
//! `genre=` API path) — see README.md.
//!
//! One instance serves exactly one call (freeze §1.1): the bump arena is
//! never reset or freed inside `mw_invoke` (the host's `mw_alloc` writes
//! land in the same arena, interleaved with guest allocations, and the
//! instance is discarded afterwards). Resetting at invoke entry would
//! clobber the host-laid-out ctx buffer, so it must never happen.

#![no_std]

mod api;
mod detail;
mod entries;
mod helpers;
mod host;

pub(crate) use guest_common::arena::{
    arena_alloc, arena_concat, arena_copy, slice_static, str_of, trap,
};
pub(crate) use guest_common::ctx;
pub(crate) use guest_common::json;
pub(crate) use guest_common::jsonx;

use core::panic::PanicInfo;

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    loop {}
}

// The bump arena, the frozen `mw_*` extern block and the JSON/ctx helpers
// now live in the shared `guest-common` crate (Phase 3:
// _incoming/guest-common/, consumed by path dependency and re-exported
// above so every other module keeps its `crate::...` paths).
// `host` stays guest-local (thin module): its parse_doc/select semantics
// are pinned to the procomic line (see host.rs). The guest crate keeps only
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
