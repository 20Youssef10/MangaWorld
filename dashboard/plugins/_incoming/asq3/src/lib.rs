//! Generic Madara WASM guest — ONE binary shape serving every Madara
//! descriptor id (asq3, lekmanga, lekmangaonline, likemanga, linkmanga,
//! mangaleko, mangalionz) with the per-id deviation axes carried in the
//! signed manifest's `config` map, threaded through ctx `"config"` by
//! `WasmScraper` (additive key; guests that predate it ignore it).
//!
//! Guest ABI per `tmp/plan/wasm-contract-freeze.md` §1 (the same contract
//! `core/source/wasm/WasmRunner.kt` enforces):
//!   exports: `memory`, `mw_alloc(len:i32)->i32` (0 on failure, non-zero for
//!            len 0), `mw_invoke(entry:i32, ptr:i32, len:i32)->i64` packed
//!            FREEZE order (bits 0..31 = ptr, bits 32..63 = len) pointing at
//!            a UTF-8 JSON result document.
//!   imports (module "mw", freeze §1.3): `mw_fetch` (GET + the freeze §1.7
//!            POST for the chapter ladder), `mw_parse`, `mw_select_text`,
//!            `mw_select_attr`, `mw_select_html`, `mw_resolve_url`,
//!            `mw_log`. The host does ALL HTML parsing; this guest only
//!            orchestrates strings/arrays and builds result JSON by hand —
//!            `no_std`, core only, no allocator beyond the bump arena below.
//!
//! Entry ids (freeze §1.2): 0=home, 1=detail, 2=pages, 3=search, 4=browse,
//! 5=genres. The LOGIC is ported entry-for-entry from the Kotlin
//! `MadaraBaseScraper` (+ `BaseScraperImpl` helpers and `ScraperText`),
//! including the DescriptorScraper config axes: `listPath`,
//! `chapterListStrategy`, `chapterAjaxPath`, `chapterAction`,
//! `imageRefererPolicy`, the manifest `chapterListSelector` override, and
//! the verified-dead `searchAction` (read by nobody — see README.md).
//! Card/row parsing re-parses each element's outerHTML as a fragment
//! document (areascans grid precedent) so scoped reads stay faithful
//! under the document-wide host `mw_select_*` surface; pages with many
//! cards/rows fall back to doc-wide parallel lists (see README.md).
//!
//! One instance serves exactly one call (freeze §1.1): the bump arena is
//! never reset or freed inside `mw_invoke` (the host's `mw_alloc` writes
//! land in the same arena, interleaved with guest allocations, and the
//! instance is discarded afterwards). Resetting at invoke entry would
//! clobber the host-laid-out ctx buffer, so it must never happen.

#![no_std]

mod ajax;
mod chapters;
mod cfg;
mod detail;
mod entries;
mod grid;
mod helpers;
mod text;

pub(crate) use guest_common::arena::{
    arena_alloc, arena_concat, arena_copy, slice_static, str_of, trap,
};
pub(crate) use guest_common::ctx;
pub(crate) use guest_common::host;
pub(crate) use guest_common::json;

use core::panic::PanicInfo;

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    loop {}
}

// The bump arena, the frozen `mw_*` extern block and the json/host
// helpers now live in the shared `guest-common` crate (Phase 0b spike:
// _incoming/guest-common/, consumed by path dependency and re-exported
// above so every other module keeps its `crate::…` paths). The arena is
// still never reset inside an invoke (see the module docs above); the
// guest crate keeps only its exports: the panic handler and `mw_alloc`
// below delegate to `guest_common::arena::host_alloc`.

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
