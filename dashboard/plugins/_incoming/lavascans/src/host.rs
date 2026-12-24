// Host import wrappers (mw_*) — MangaReader-local variant (Phase 2).
//
// The fetch wrappers are byte-identical with the Madara sign and are
// re-exported from `guest_common::host`; `parse_doc` + `select_*` stay
// local for two MangaReader-pinned semantics (verified against the
// pre-migration pin `7966b577…`):
// - `parse_doc` keeps the empty-only guard (fuller stub doc); a
//   whitespace-only body still reaches the bridge, which refuses blank
//   parse input and traps — the superset Madara whitespace guard would
//   turn that trap into an empty document at every probing call site
//   (detail/browse/search fallbacks, home, genres, pages), so it is NOT
//   adopted wholesale here.
// - `select_*` keep the exact-count `parse_string_array_exact` (the
//   fixed 1,000-item header exhausts the arena on fragment-heavy pages).

pub(crate) use guest_common::host::{
    fetch_get, fetch_get_h, log_line, resolve_url, try_fetch_get_h, try_fetch_post,
};

use guest_common::arena::{ptr_len, slice_static, trap, unpack};
use guest_common::host::{mw_parse, mw_select_attr, mw_select_html, mw_select_text};
use guest_common::json::{parse_string_array_exact, StrList};

pub(crate) fn parse_doc(html: &'static [u8], base: Option<&str>) -> i32 {
    // The bridge refuses blank parse input (requiredString rejects blank
    // strings), while the Kotlin base parses an empty 200 body into an
    // empty Jsoup document (all selects empty). Substitute a minimal
    // empty document so probing paths degrade exactly like the base
    // instead of trapping on an empty body.
    let html: &[u8] = if html.is_empty() {
        b"<html><head></head><body></body></html>"
    } else {
        html
    };
    let (bp, bl) = match base {
        Some(b) => ptr_len(b),
        None => (0, 0),
    };
    let h = unsafe { mw_parse(html.as_ptr() as usize as i32, html.len() as i32, bp, bl) };
    if h <= 0 {
        trap();
    }
    h
}

pub(crate) fn select_text(handle: i32, selector: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let v = unsafe { mw_select_text(handle, sp, sl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array_exact(slice_static(p, l))
}

pub(crate) fn select_attr(handle: i32, selector: &str, attr: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let (ap, al) = ptr_len(attr);
    let v = unsafe { mw_select_attr(handle, sp, sl, ap, al) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array_exact(slice_static(p, l))
}

pub(crate) fn select_html(handle: i32, selector: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let v = unsafe { mw_select_html(handle, sp, sl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array_exact(slice_static(p, l))
}
