// Host import wrappers (mw_*); moved verbatim, see README.md.

use crate::json::{parse_string_array, StrList};
use crate::{mw_fetch, mw_log, mw_parse, mw_resolve_url, mw_select_attr, mw_select_text};
use crate::{ptr_len, slice_static, str_of, trap, unpack, EMPTY};

// ─── Host import wrappers (JS throw == trap here; the runner maps the
// recorded import error code back onto the ScriptException hierarchy) ───────

/// Fallible fetch (None on import error 2 / MW_ERR_HTTP): list entries
/// degrade to empty DTOs on failure instead of trapping the guest, mirroring
/// the builtin oracle's catch-to-empty list behaviour. Detail/pages primary
/// fetches keep using fetch_get (failure legitimately surfaces).
pub(crate) fn fetch_opt(url: &str) -> Option<&'static [u8]> {
    let (mp, ml) = ptr_len("GET");
    let (up, ul) = ptr_len(url);
    let (hp, hl) = ptr_len("{}");
    let body_ptr = core::ptr::addr_of!(EMPTY) as usize as i32;
    let v = unsafe { mw_fetch(mp, ml, up, ul, body_ptr, 0, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        None
    } else {
        Some(slice_static(p, l))
    }
}

pub(crate) fn fetch_get(url: &str) -> &'static [u8] {
    let (mp, ml) = ptr_len("GET");
    let (up, ul) = ptr_len(url);
    let (hp, hl) = ptr_len("{}");
    let body_ptr = core::ptr::addr_of!(EMPTY) as usize as i32;
    let v = unsafe { mw_fetch(mp, ml, up, ul, body_ptr, 0, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    slice_static(p, l)
}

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

pub(crate) fn resolve_url(handle: i32, href: &str) -> &'static str {
    let (hp, hl) = ptr_len(href);
    let v = unsafe { mw_resolve_url(handle, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    str_of(slice_static(p, l))
}

pub(crate) fn log_line(level: &str, msg: &str) {
    let (lp, ll) = ptr_len(level);
    let (mp, ml) = ptr_len(msg);
    let _ = unsafe { mw_log(lp, ll, mp, ml) };
}

