// Host import wrappers (mw_*). Adapted from the manonga guest's host.rs:
// procomic adds a non-trapping fetch variant because the builtin catches
// generic API failures at most entries and falls back to SSR HTML (while
// Cloudflare detection still traps — see api.rs).

use crate::json::{parse_string_array, StrList, Writer};
use crate::{
    mw_fetch, mw_log, mw_parse, mw_select_attr, mw_select_text, ptr_len, slice_static, trap,
    unpack, EMPTY,
};

/// Builds the `headers_json` object for `mw_fetch` from name/value pairs.
pub(crate) fn json_headers(pairs: &[(&str, &str)]) -> &'static str {
    let mut w = Writer::new(256);
    w.push(b'{');
    for (i, (k, v)) in pairs.iter().enumerate() {
        if i > 0 {
            w.push(b',');
        }
        w.quoted(k);
        w.push(b':');
        w.quoted(v);
    }
    w.push(b'}');
    crate::str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

/// Non-trapping GET: `None` exactly when the host reports an error sentinel
/// (non-2xx, transport failure, off-allowlist host, quota) — the guest-side
/// equivalent of the builtin's caught generic `Exception`.
pub(crate) fn fetch_opt_h(url: &str, headers_json: &str) -> Option<&'static [u8]> {
    let (mp, ml) = ptr_len("GET");
    let (up, ul) = ptr_len(url);
    let (hp, hl) = ptr_len(headers_json);
    let body_ptr = core::ptr::addr_of!(EMPTY) as usize as i32;
    let v = unsafe { mw_fetch(mp, ml, up, ul, body_ptr, 0, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        None
    } else {
        Some(slice_static(p, l))
    }
}

/// Trapping GET: the builtin lets the failure escape the entry.
pub(crate) fn fetch_get_h(url: &str, headers_json: &str) -> &'static [u8] {
    match fetch_opt_h(url, headers_json) {
        Some(b) => b,
        None => trap(),
    }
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

pub(crate) fn log_line(level: &str, msg: &str) {
    let (lp, ll) = ptr_len(level);
    let (mp, ml) = ptr_len(msg);
    let _ = unsafe { mw_log(lp, ll, mp, ml) };
}
