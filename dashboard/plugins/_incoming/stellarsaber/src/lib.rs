//! Generic MangaReader-theme WASM guest (Phase 8) — a config-driven port
//! of `MangaReaderBaseScraper` (app/.../core/data/remote/scraper/
//! MangaReaderBaseScraper.kt), serving hijala, lavascans and stellarsaber
//! from IDENTICAL source. The three ids differ only through the ctx
//! `config` object (PluginConfigKeys literals): `listPath` (hijala
//! `/manga/`, lavascans `/browse-manga/`, stellarsaber default `/manga/`),
//! `chapterOwnershipPrefix` presence (hijala only — enables the
//! hijalaOwnsChapter rule, ported in mr.rs), and `stellarFlavourReader`
//! `"true"` (stellarsaber only — flavour `.bin` reader slots; the CDN key
//! fetch itself stays app-side, see README.md §Flavour key trigger).
//!
//! Guest ABI per `tmp/plan/wasm-contract-freeze.md` §1 (the same contract
//! `core/source/wasm/WasmRunner.kt` enforces):
//!   exports: `memory`, `mw_alloc(len:i32)->i32` (0 on failure, non-zero for
//!            len 0), `mw_invoke(entry:i32, ptr:i32, len:i32)->i64` packed
//!            FREEZE order (bits 0..31 = ptr, bits 32..63 = len) pointing at
//!            a UTF-8 JSON result document.
//!   imports (module "mw", freeze §1.3): `mw_fetch`, `mw_parse`,
//!   `mw_select_text`, `mw_select_attr`, `mw_select_html`, `mw_resolve_url`,
//!   `mw_log`. The host does ALL HTML parsing; this guest only
//!   orchestrates strings/arrays and builds result JSON by hand —
//!   `no_std`, core only, no allocator beyond the bump arena below. This
//!   guest issues GET fetches only (no POST): the one POST in the base
//!   (the flavour key fetch) is app-side by design.
//!
//! Entry ids (freeze §1.2): 0=home, 1=detail, 2=pages, 3=search, 4=browse,
//! 5=genres. Logic is ported entry-for-entry from MangaReaderBaseScraper
//! (same routes, selectors, skip rules, pagination and sort rules); see
//! `src/README.md` for the areascans-template reuse decisions, the
//! flavour key-trigger design, and documented divergences. Scaffolding
//! (json.rs/host.rs/helpers.rs/ctx.rs base) is adapted from the areascans
//! guest; per-card fields come from fragment re-parses scoped to each
//! card (the areascans grid.rs approach), with a bounded parallel-list
//! fallback when a page would exceed the per-call document quota.
//!
//! One instance serves exactly one call (freeze §1.1): the bump arena is
//! never reset or freed inside `mw_invoke` (the host's `mw_alloc` writes
//! land in the same arena, interleaved with guest allocations, and the
//! instance is discarded afterwards). Resetting at invoke entry would
//! clobber the host-laid-out ctx buffer, so it must never happen.

#![no_std]

mod ctx;
mod detail;
mod entries;
mod grid;
mod helpers;
mod home;
mod host;
mod json;
mod mr;
mod pages;
mod parallel;

use core::panic::PanicInfo;

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    loop {}
}

#[link(wasm_import_module = "mw")]
extern "C" {
    pub(crate) fn mw_fetch(
        method_ptr: i32,
        method_len: i32,
        url_ptr: i32,
        url_len: i32,
        body_ptr: i32,
        body_len: i32,
        headers_ptr: i32,
        headers_len: i32,
    ) -> i64;
    pub(crate) fn mw_parse(html_ptr: i32, html_len: i32, base_ptr: i32, base_len: i32) -> i32;
    pub(crate) fn mw_select_text(handle: i32, sel_ptr: i32, sel_len: i32) -> i64;
    pub(crate) fn mw_select_attr(
        handle: i32,
        sel_ptr: i32,
        sel_len: i32,
        attr_ptr: i32,
        attr_len: i32,
    ) -> i64;
    pub(crate) fn mw_select_html(handle: i32, sel_ptr: i32, sel_len: i32) -> i64;
    pub(crate) fn mw_resolve_url(handle: i32, href_ptr: i32, href_len: i32) -> i64;
    pub(crate) fn mw_log(level_ptr: i32, level_len: i32, msg_ptr: i32, msg_len: i32) -> i32;
}

// ─── Bump arena (guest allocations + host `mw_alloc` share it) ──────────────
//
// 16 MiB (manonga shape): admits the manifest's 10 MiB per-fetch cap plus the
// select-result JSON and a growable result writer on top, while the module's
// declared initial memory stays far below the freeze Q15 ceiling (2,048
// pages). The zero-initialised static is BSS — it does not inflate the file.
const HEAP_SIZE: usize = 16 * 1024 * 1024;
static mut HEAP: [u8; HEAP_SIZE] = [0; HEAP_SIZE];
static mut NEXT: usize = 4096; // leave the low memory region to Rust data/stack
pub(crate) static EMPTY: u8 = 0;

pub(crate) fn trap() -> ! {
    // Real Wasm `unreachable` (cf. wasm-contract-guest-lib.rs): Chicory
    // surfaces it as a trap; the runner then maps any recorded import error
    // code, else ScriptResultException (freeze §1.4). Used where the Kotlin
    // builtin throws, and for host-import refusals on mandatory fetches.
    core::arch::wasm32::unreachable()
}

fn arena_alloc_raw(need: usize) -> *mut u8 {
    let need = (need + 7) & !7usize;
    unsafe {
        let start = NEXT;
        let end = match start.checked_add(need) {
            Some(e) => e,
            None => return core::ptr::null_mut(),
        };
        if end > HEAP_SIZE {
            return core::ptr::null_mut();
        }
        NEXT = end;
        (core::ptr::addr_of_mut!(HEAP) as *mut u8).add(start)
    }
}

pub(crate) fn arena_alloc(n: usize) -> *mut u8 {
    let p = arena_alloc_raw(n);
    if p.is_null() {
        trap();
    }
    p
}

#[no_mangle]
pub extern "C" fn mw_alloc(size: i32) -> i32 {
    if size < 0 {
        return 0;
    }
    // Freeze §1.2: len == 0 must still return a non-zero pointer (the host's
    // success signal for legitimately empty results).
    let want = if size == 0 { 8usize } else { size as usize };
    let p = arena_alloc_raw(want);
    if p.is_null() {
        0
    } else {
        p as usize as i32
    }
}

/// Slice of arena/host memory. Sound here because the bump arena never
/// moves, is never freed, and the instance lives for exactly one call.
pub(crate) fn slice_static(ptr: i32, len: i32) -> &'static [u8] {
    if ptr <= 0 || len <= 0 {
        return &[];
    }
    unsafe { core::slice::from_raw_parts(ptr as *const u8, len as usize) }
}

pub(crate) fn str_of(bytes: &'static [u8]) -> &'static str {
    core::str::from_utf8(bytes).unwrap_or("")
}

pub(crate) fn ptr_len(s: &str) -> (i32, i32) {
    (s.as_ptr() as usize as i32, s.len() as i32)
}

pub(crate) fn unpack(v: i64) -> (i32, i32) {
    // Freeze §1.2 packing: bits 0..31 = ptr, bits 32..63 = len.
    (v as i32, (v >> 32) as i32)
}

pub(crate) fn arena_copy(bytes: &[u8]) -> &'static [u8] {
    if bytes.is_empty() {
        return &[];
    }
    let p = arena_alloc(bytes.len());
    unsafe {
        core::ptr::copy_nonoverlapping(bytes.as_ptr(), p, bytes.len());
        core::slice::from_raw_parts(p, bytes.len())
    }
}

pub(crate) fn arena_concat(parts: &[&str]) -> &'static str {
    let mut total = 0usize;
    for p in parts {
        total += p.len();
    }
    if total == 0 {
        return "";
    }
    let buf = arena_alloc(total);
    let mut off = 0usize;
    for p in parts {
        unsafe {
            core::ptr::copy_nonoverlapping(p.as_ptr(), buf.add(off), p.len());
        }
        off += p.len();
    }
    str_of(unsafe { core::slice::from_raw_parts(buf, total) })
}

#[no_mangle]
pub extern "C" fn mw_invoke(entry_id: i32, ptr: i32, len: i32) -> i64 {
    let ctx_bytes: &'static [u8] = slice_static(ptr, len);
    let ctx = ctx::parse_ctx(ctx_bytes);
    match entry_id {
        0 => entries::entry_home(&ctx),
        1 => detail::entry_detail(&ctx),
        2 => pages::entry_pages(&ctx),
        3 => entries::entry_search(&ctx),
        4 => entries::entry_browse(&ctx),
        5 => entries::entry_genres(&ctx),
        _ => trap(), // freeze §1.2: out-of-range ids trap, never guess
    }
}
