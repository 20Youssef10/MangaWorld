// Host import wrappers (mw_*) — guest-common superset (Phase 0b spike).
// Core = the Madara variant verbatim (fetch_raw family incl. the
// blank-body parse_doc guard), plus the additive alias wrappers other
// guest lines use (fetch_get_headers/fetch_opt*/fetch_post_opt/
// json_headers), which asq3 never calls. See guest-common README.md.

// Host import wrappers (mw_*). Base shapes moved from the manonga guest
// (see README.md); the *_try / headered / POST wrappers are the additions
// this port needs where the Kotlin builtin probes and falls through
// instead of failing (detail pagination, AJAX fallbacks).

use crate::arena::{ptr_len, slice_static, str_of, trap, unpack, EMPTY};
use crate::json::{parse_string_array, StrList, Writer};

#[link(wasm_import_module = "mw")]
extern "C" {
    pub fn mw_fetch(
        method_ptr: i32,
        method_len: i32,
        url_ptr: i32,
        url_len: i32,
        body_ptr: i32,
        body_len: i32,
        headers_ptr: i32,
        headers_len: i32,
    ) -> i64;
    pub fn mw_parse(html_ptr: i32, html_len: i32, base_ptr: i32, base_len: i32) -> i32;
    pub fn mw_select_text(handle: i32, sel_ptr: i32, sel_len: i32) -> i64;
    pub fn mw_select_attr(
        handle: i32,
        sel_ptr: i32,
        sel_len: i32,
        attr_ptr: i32,
        attr_len: i32,
    ) -> i64;
    pub fn mw_select_html(handle: i32, sel_ptr: i32, sel_len: i32) -> i64;
    pub fn mw_resolve_url(handle: i32, href_ptr: i32, href_len: i32) -> i64;
    pub fn mw_log(level_ptr: i32, level_len: i32, msg_ptr: i32, msg_len: i32) -> i32;
}

// ─── Host import wrappers ────────────────────────────────────────────────────
//
// Mandatory-fetch wrappers TRAP on an import error (the freeze §1.4 runner
// mapping then reconstructs the exception class from the recorded import
// code — the guest-side analogue of a Kotlin throw out of fetchDocument).
// The *_try wrappers instead return None: freeze §1.3 explicitly allows a
// guest to catch an import error and recover, which is what the Kotlin
// builtins do at their probe/fallback sites (`runCatching{...}.getOrNull()`,
// try/catch around the AJAX calls).

fn fetch_raw(method: &str, url: &str, body: &[u8], headers_json: &str) -> Option<&'static [u8]> {
    let (mp, ml) = ptr_len(method);
    let (up, ul) = ptr_len(url);
    let (hp, hl) = ptr_len(headers_json);
    let (bp, bl) = if body.is_empty() {
        (core::ptr::addr_of!(EMPTY) as usize as i32, 0)
    } else {
        (body.as_ptr() as usize as i32, body.len() as i32)
    };
    let v = unsafe { mw_fetch(mp, ml, up, ul, bp, bl, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        return None;
    }
    Some(slice_static(p, l))
}

pub fn fetch_get(url: &str) -> &'static [u8] {
    match fetch_raw("GET", url, &[], "{}") {
        Some(b) => b,
        None => trap(),
    }
}

pub fn fetch_get_h(url: &str, headers_json: &str) -> &'static [u8] {
    match fetch_raw("GET", url, &[], headers_json) {
        Some(b) => b,
        None => trap(),
    }
}

/// Probing GET: None on any host refusal (HTTP error, transport, quota).
/// Used where the builtin catches the failure and breaks/falls through.
pub fn try_fetch_get_h(url: &str, headers_json: &str) -> Option<&'static [u8]> {
    fetch_raw("GET", url, &[], headers_json)
}

/// Probing POST (freeze §1.7): None on any host refusal. The caller sets
/// Content-Type itself in `headers_json` (the host owns Content-Length);
/// a guest-supplied Cookie/Content-Length is a bridge error host-side.
pub fn try_fetch_post(url: &str, body: &str, headers_json: &str) -> Option<&'static [u8]> {
    fetch_raw("POST", url, body.as_bytes(), headers_json)
}

/// Alias under the azora/mangasid naming (same trapping headered GET).
pub fn fetch_get_headers(url: &str, headers_json: &str) -> &'static [u8] {
    fetch_get_h(url, headers_json)
}

/// Non-trapping GET with no guest headers (azora/mangasid `fetch_opt`).
pub fn fetch_opt(url: &str) -> Option<&'static [u8]> {
    fetch_raw("GET", url, &[], "{}")
}

/// Non-trapping headered GET under the mesh/procomic name.
pub fn fetch_opt_h(url: &str, headers_json: &str) -> Option<&'static [u8]> {
    try_fetch_get_h(url, headers_json)
}

/// Alias for `try_fetch_get_h` under the azora/mangasid name.
pub fn fetch_opt_headers(url: &str, headers_json: &str) -> Option<&'static [u8]> {
    try_fetch_get_h(url, headers_json)
}

/// Non-trapping POST under the mangasid reader-unlock name (body is a
/// JSON document; equivalent to `try_fetch_post`).
pub fn fetch_post_opt(
    url: &str,
    body_json: &str,
    headers_json: &str,
) -> Option<&'static [u8]> {
    try_fetch_post(url, body_json, headers_json)
}

/// Builds the `headers_json` object for `mw_fetch` from name/value pairs
/// (meshmanga/procomic helper; harmless when unused).
pub fn json_headers(pairs: &[(&str, &str)]) -> &'static str {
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
    str_of(unsafe { core::slice::from_raw_parts(w.ptr, w.len) })
}

pub fn parse_doc(html: &'static [u8], base: Option<&str>) -> i32 {
    // Empty/blank bodies parse as an empty document, mirroring
    // `Jsoup.parse("")` in the Kotlin base: the bridge refuses blank
    // `mw_parse` input (requiredString), which otherwise traps probing
    // fetches that legitimately return empty bodies (the
    // lekmangaonline `/manga/` probe miss, CI run 49113803592).
    let html: &'static [u8] = if html
        .iter()
        .all(|b| matches!(b, b' ' | b'\t' | b'\n' | b'\r'))
    {
        b"<html></html>"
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

pub fn select_text(handle: i32, selector: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let v = unsafe { mw_select_text(handle, sp, sl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array(slice_static(p, l))
}

pub fn select_attr(handle: i32, selector: &str, attr: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let (ap, al) = ptr_len(attr);
    let v = unsafe { mw_select_attr(handle, sp, sl, ap, al) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array(slice_static(p, l))
}

pub fn select_html(handle: i32, selector: &str) -> StrList {
    let (sp, sl) = ptr_len(selector);
    let v = unsafe { mw_select_html(handle, sp, sl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    parse_string_array(slice_static(p, l))
}

pub fn resolve_url(handle: i32, href: &str) -> &'static str {
    let (hp, hl) = ptr_len(href);
    let v = unsafe { mw_resolve_url(handle, hp, hl) };
    let (p, l) = unpack(v);
    if p == 0 {
        trap();
    }
    str_of(slice_static(p, l))
}

pub fn log_line(level: &str, msg: &str) {
    let (lp, ll) = ptr_len(level);
    let (mp, ml) = ptr_len(msg);
    let _ = unsafe { mw_log(lp, ll, mp, ml) };
}
