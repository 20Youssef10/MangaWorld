// Host import wrappers (mw_*) — mangasid-local thin variant (Phase 3).
//
// The fetch wrappers (and resolve/log where this guest lines used them)
// are re-exported from `guest_common::host` (bodies identical to the
// former local ones). parse_doc keeps the mangasid-line no-guard semantics (blank/whitespace bodies reach `mw_parse` and trap there, as today); guest-common's Madara whitespace guard is NOT adopted. select_* keep the grow-line `parse_string_array` (local json shim).


pub(crate) use guest_common::host::{fetch_get, fetch_get_headers, fetch_opt, fetch_opt_headers, fetch_post_opt, resolve_url, log_line};


use guest_common::arena::{ptr_len, slice_static, trap, unpack};

use guest_common::host::{mw_parse, mw_select_attr, mw_select_html, mw_select_text};

use crate::json::{parse_string_array, StrList};

pub(crate) fn parse_doc(html: &'static [u8], base: Option<&str>) -> i32 {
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
    parse_string_array(slice_static(p, l))
}

pub(crate) fn select_attr(handle: i32, selector: &str, attr: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let (ap, al) = ptr_len(attr);
    let v = unsafe { mw_select_attr(handle, sp, sl, ap, al) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array(slice_static(p, l))
}

pub(crate) fn select_html(handle: i32, selector: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let v = unsafe { mw_select_html(handle, sp, sl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array(slice_static(p, l))
}
